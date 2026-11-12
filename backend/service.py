"""Authoritative session and ranked state machine. Provider calls never run in a transaction."""

import hashlib
import json
import time
import uuid

from fastapi import HTTPException

from models import GradeResponse, StartRequest
from scoring import award, observe, pairwise_rp, segment_score

MAX_CHECKPOINTS = 32  # Bound the private Firestore session document well below 1 MiB.
LEASE_MS = 120_000
SESSION_LIFETIME_MS = 24 * 60 * 60 * 1000


def fail(status, code, message):
    raise HTTPException(status, detail={"code": code, "message": message})


def user_path(uid):
    return f"users/{uid}"


def session_path(sid):
    return f"backendSessions/{sid}"


def require_session(tx, sid, uid):
    session = tx.get(session_path(sid))
    if session is None or session["ownerUid"] != uid:
        fail(404, "session_not_found", "Session not found.")
    return session


def require_live(session, now):
    if session["status"] == "finished":
        fail(409, "session_finished", "This session is already finished.")
    if now - session["startedAtMs"] > SESSION_LIFETIME_MS:
        fail(409, "session_expired", "Session expired; finish it as abandoned.")


def no_pending(session):
    if session.get("pendingCheckpoint"):
        fail(409, "checkpoint_pending", "Retry the pending checkpoint before this transition.")


class StudyService:
    def __init__(self, store, blobs, settings, grader, clock=None):
        self.store, self.blobs, self.settings, self.grader = store, blobs, settings, grader
        self.clock = clock or (lambda: int(time.time() * 1000))

    def duration(self, seconds):
        allowed = {1500, 2700, 3600, 5400} | ({120} if self.settings.fast_sessions else set())
        if seconds not in allowed:
            fail(422, "invalid_duration", "Choose a supported session duration.")

    def material(self, tx, material_id, uid, room=None):
        material = tx.get(f"backendMaterials/{material_id}")
        allowed = material and material["ownerUid"] == uid
        if room:
            allowed = uid in room.get("battleMemberIds", []) and material_id == room.get("battleMaterialId")
        if not material or not allowed:
            fail(404, "material_not_found", "Material is unavailable. Upload it again.")
        return material

    def _new_session(self, tx, payload, uid, now, room_code=None):
        existing = tx.get(session_path(payload.sessionId))
        intent = {**payload.model_dump(), "roomCode": room_code}
        if existing:
            if existing["ownerUid"] != uid:
                fail(404, "session_not_found", "Session not found.")
            if existing["intent"] != intent:
                fail(409, "idempotency_conflict", "Session ID was used with different settings.")
            return {"sessionId": payload.sessionId, "startedAtMs": existing["startedAtMs"]}
        if not tx.get(user_path(uid)):
            fail(409, "profile_required", "Complete your profile first.")
        pointer_path = f"backendUsers/{uid}"
        pointer = tx.get(pointer_path) or {}
        if pointer.get("activeSessionId"):
            fail(409, "active_session", "Finish your existing session first.")
        session = {
            **payload.model_dump(),
            "intent": intent,
            "ownerUid": uid,
            "roomCode": room_code,
            "status": "running",
            "startedAtMs": now,
            "activeSinceMs": now,
            "activeMs": 0,
            "pausedAtMs": None,
            "pauseCounted": False,
            "interruptions": 0,
            "segmentInterruptions": 0,
            "segmentStartSeconds": 0,
            "segments": [],
            "checkpoints": {},
            "pendingCheckpoint": None,
            "creditedPages": [],
            "pauseGeneration": 0,
            "checkpointGeneration": -1,
            "lastPageReached": payload.startPage,
        }
        tx.put(session_path(payload.sessionId), session)
        tx.put(pointer_path, {"activeSessionId": payload.sessionId})
        return {"sessionId": payload.sessionId, "startedAtMs": now}

    def start(self, payload, uid):
        self.duration(payload.durationSeconds)
        now = self.clock()

        def execute(tx):
            material = self.material(tx, payload.materialId, uid)
            if payload.startPage > material["pageCount"]:
                fail(422, "invalid_page", "Start page is outside the material.")
            return self._new_session(tx, payload, uid, now)

        return self.store.run(execute)

    def active_session(self, uid):
        """Owner-only recovery after reinstall or a lost local UUID; no private answers."""

        def execute(tx):
            pointer = tx.get(f"backendUsers/{uid}") or {}
            sid = pointer.get("activeSessionId")
            if not sid:
                return {"session": None}
            session = require_session(tx, sid, uid)
            if session["status"] == "finished":
                return {"session": None}
            return {
                "session": {**self.state(session), "topic": session["topic"], "roomCode": session["roomCode"]}
            }

        return self.store.run(execute)

    @staticmethod
    def state(session):
        return {
            "sessionId": session["sessionId"],
            "startedAtMs": session["startedAtMs"],
            "status": session["status"],
            "activeSeconds": session["activeMs"] // 1000,
            "interruptions": session["interruptions"],
            "pausedAtMs": session["pausedAtMs"],
        }

    def transition(self, sid, uid, pause):
        now = self.clock()

        def execute(tx):
            session = require_session(tx, sid, uid)
            require_live(session, now)
            if not pause:
                no_pending(session)
            observe(session, now)
            if pause and session["status"] == "running":
                session.update(
                    status="paused",
                    pausedAtMs=now,
                    pauseCounted=False,
                    pauseGeneration=session["pauseGeneration"] + 1,
                )
            elif not pause and session["status"] == "paused":
                session.update(status="running", activeSinceMs=now, pausedAtMs=None)
            tx.put(session_path(sid), session)
            return self.state(session)

        return self.store.run(execute)

    def checkpoint(self, payload, uid):
        now = self.clock()
        fingerprint = hashlib.sha256(json.dumps(payload.model_dump(), sort_keys=True).encode()).hexdigest()
        token = str(uuid.uuid4())

        def reserve(tx):
            room = None
            session = None
            if payload.sessionId:
                session = require_session(tx, payload.sessionId, uid)
                saved = session["checkpoints"].get(payload.checkpointId)
                if saved:
                    if saved["fingerprint"] != fingerprint:
                        fail(409, "idempotency_conflict", "Checkpoint ID was used with a different request.")
                    return {"saved": self.checkpoint_response(session, saved)}
                require_live(session, now)
                if session["materialId"] != payload.materialId:
                    fail(422, "material_mismatch", "Checkpoint material does not match the session.")
                if session["roomCode"]:
                    room = tx.get(f"rooms/{session['roomCode']}")
                    self._check_battle_deadline(room, now)
                pending = session.get("pendingCheckpoint")
                if pending:
                    if pending["id"] != payload.checkpointId or pending["fingerprint"] != fingerprint:
                        fail(409, "checkpoint_pending", "A different checkpoint is already pending.")
                    if pending["leaseUntilMs"] > now:
                        fail(409, "checkpoint_pending", "This checkpoint is being graded. Retry shortly.")
                elif (
                    session["checkpointGeneration"] == session["pauseGeneration"]
                    and session["status"] == "paused"
                ):
                    fail(409, "resume_required", "Resume before recording another checkpoint.")
                if len(session["segments"]) >= MAX_CHECKPOINTS:
                    fail(409, "checkpoint_limit", "Session checkpoint limit reached.")
            material = self.material(tx, payload.materialId, uid, room)
            if payload.toPage > material["pageCount"] or (
                session and payload.fromPage < session["startPage"]
            ):
                fail(422, "invalid_page", "Checkpoint page range is outside this session's material.")
            if session:
                active = observe(session, now)
                if active <= session["segmentStartSeconds"]:
                    fail(409, "no_active_time", "Study before recording another checkpoint.")
                if session["status"] == "running":
                    session.update(
                        status="paused",
                        pausedAtMs=now,
                        pauseCounted=False,
                        pauseGeneration=session["pauseGeneration"] + 1,
                    )
                session["pendingCheckpoint"] = {
                    "id": payload.checkpointId,
                    "fingerprint": fingerprint,
                    "token": token,
                    "leaseUntilMs": now + LEASE_MS,
                    "activeSeconds": active,
                }
                tx.put(session_path(payload.sessionId), session)
            return {"material": material}

        reservation = self.store.run(reserve)
        if "saved" in reservation:
            return reservation["saved"]
        try:
            if payload.nothingCovered:
                grade = GradeResponse(recallScore=0, feedback="No pages were recorded for this segment.")
            else:
                pages = self.blobs.pages(payload.materialId)
                grade = self.grader(
                    pages[payload.fromPage - 1 : payload.toPage], payload.fromPage, payload.summary
                )
        except Exception:
            if payload.sessionId:
                self._release_checkpoint(payload.sessionId, uid, token)
            raise
        reflected = sorted({p for p in grade.pagesReflected if payload.fromPage <= p <= payload.toPage})
        material = reservation["material"]
        response = {
            **grade.model_dump(),
            "pagesReflected": reflected,
            "wordsCovered": 0
            if payload.nothingCovered
            else sum(material["pageWordCounts"][payload.fromPage - 1 : payload.toPage]),
        }
        if not payload.sessionId:
            return response

        def commit(tx):
            session = require_session(tx, payload.sessionId, uid)
            saved = session["checkpoints"].get(payload.checkpointId)
            if saved:
                return self.checkpoint_response(session, saved)
            pending = session.get("pendingCheckpoint")
            if session["status"] == "finished" or not pending or pending["token"] != token:
                fail(409, "checkpoint_lease_lost", "Retry this checkpoint with its original ID.")
            # Timing was frozen at reservation, independent of provider latency/retries.
            seconds = pending["activeSeconds"] - session["segmentStartSeconds"]
            interruptions = session["interruptions"] - session["segmentInterruptions"]
            credit_pages = [p for p in reflected if p not in session["creditedPages"]]
            words = sum(material["pageWordCounts"][p - 1] for p in credit_pages)
            segment = {
                "fromPage": payload.fromPage,
                "toPage": payload.toPage,
                "pagesCovered": 0 if payload.nothingCovered else payload.toPage - payload.fromPage + 1,
                "wordsCovered": words,
                "activeSeconds": seconds,
                "recallScore": grade.recallScore,
                "paceWpm": int(words * 60 / seconds),
                "interruptions": interruptions,
                **segment_score(words, seconds, grade.recallScore, interruptions),
                "pagesReflected": reflected,
                "pageWordCounts": material["pageWordCounts"],
                "feedback": grade.feedback,
                "keyPointsMissed": grade.keyPointsMissed,
                "didNotCoverAnything": payload.nothingCovered,
            }
            result = {**response, "wordsCovered": words, "segment": segment}
            session["segments"].append(segment)
            session["creditedPages"] = sorted(set(session["creditedPages"] + credit_pages))
            # Reference immutable raw segments instead of embedding another complete
            # copy per receipt. Terminal results already keep the capped history copy.
            session["checkpoints"][payload.checkpointId] = {
                "fingerprint": fingerprint,
                "segmentIndex": len(session["segments"]) - 1,
            }
            session.update(
                pendingCheckpoint=None,
                segmentStartSeconds=pending["activeSeconds"],
                segmentInterruptions=session["interruptions"],
                checkpointGeneration=session["pauseGeneration"],
            )
            if not payload.nothingCovered:
                session["lastPageReached"] = max(session["lastPageReached"], payload.toPage)
            tx.put(session_path(payload.sessionId), session)
            return result

        return self.store.run(commit)

    @staticmethod
    def checkpoint_response(session, receipt):
        segment = session["segments"][receipt["segmentIndex"]]
        keys = ("recallScore", "wordsCovered", "feedback", "keyPointsMissed", "pagesReflected")
        return {**{key: segment[key] for key in keys}, "segment": segment}

    def _release_checkpoint(self, sid, uid, token):
        def execute(tx):
            session = require_session(tx, sid, uid)
            if (session.get("pendingCheckpoint") or {}).get("token") == token:
                session["pendingCheckpoint"] = None
                tx.put(session_path(sid), session)

        self.store.run(execute)

    def finish(self, sid, uid, abandoned):
        now = self.clock()

        def execute(tx):
            session = require_session(tx, sid, uid)
            if session["status"] == "finished":
                return session["result"]
            room_path = f"rooms/{session['roomCode']}" if session["roomCode"] else None
            room = tx.get(room_path) if room_path else None
            if room_path and room is None:
                fail(409, "room_missing", "The ranked room is unavailable.")
            forfeited = abandoned or bool(room and now > room["battleDeadlineAtMs"])
            if not forfeited:
                require_live(session, now)
            pending = session.get("pendingCheckpoint")
            if pending:
                if not forfeited or pending["leaseUntilMs"] > now:
                    no_pending(session)
                session["pendingCheckpoint"] = None
            observe(session, min(now, room["battleDeadlineAtMs"]) if room else now)
            if not forfeited and session["activeMs"] < session["durationSeconds"] * 1000:
                fail(409, "session_incomplete", "Complete the committed active time or abandon this session.")
            profile = tx.get(user_path(uid))
            if profile is None:
                fail(409, "profile_required", "Your profile is unavailable.")
            result = award(profile, session, now, forfeited, fast=self.settings.fast_sessions)
            session.update(status="finished", result=result)
            tx.put(user_path(uid), profile)
            tx.put(f"users/{uid}/sessions/{sid}", result)
            tx.put(session_path(sid), session)
            tx.put(f"backendUsers/{uid}", {"activeSessionId": None})
            if room:
                room.setdefault("battleResults", {})[uid] = {
                    "sessionId": sid,
                    "dawgScore": 0 if forfeited else result["dawgScore"],
                    "abandoned": forfeited,
                }
                self._settle(tx, room, now)
                tx.put(room_path, room)
            return result

        return self.store.run(execute)

    @staticmethod
    def _check_battle_deadline(room, now):
        if not room or room["status"] != "studying" or now > room["battleDeadlineAtMs"]:
            fail(409, "battle_closed", "Battle is closed; finish or forfeit your session.")

    def start_room(self, code, payload, uid):
        self.duration(payload.durationSeconds)
        now = self.clock()

        def execute(tx):
            path = f"rooms/{code}"
            room = tx.get(path)
            if not room:
                fail(404, "room_not_found", "Room not found.")
            if room.get("hostId") != uid:
                fail(403, "host_required", "Only the host can start the battle.")
            intent = payload.model_dump()
            if room.get("battleIntent"):
                if room["battleIntent"] != intent:
                    fail(409, "idempotency_conflict", "This battle already has different settings.")
                return self.room_metadata(room)
            if room.get("status") != "waiting":
                fail(409, "room_not_waiting", "Room is no longer waiting.")
            players = tx.collection(f"rooms/{code}/players", 4)
            members = sorted(player_id for player_id, _ in players)
            capacity = room.get("capacity", 3)
            if (
                type(capacity) is not int
                or capacity not in {2, 3}
                or len(members) not in {2, 3}
                or len(members) > capacity
                or uid not in members
                or room.get("playerCount") != len(members)
            ):
                fail(409, "invalid_members", "Ranked battles require 2–3 current members.")
            for member in members:
                profile = tx.get(user_path(member))
                if not profile or profile.get("isGuest") is not False:
                    fail(
                        403, "registered_members_required", "All ranked members must have non-guest profiles."
                    )
            material = self.material(tx, payload.materialId, uid)
            if payload.startPage > material["pageCount"]:
                fail(422, "invalid_page", "Start page is outside the material.")
            room.update(
                code=code,
                status="studying",
                battleMemberIds=members,
                battleIntent=intent,
                battleMaterialId=payload.materialId,
                battleTopic=payload.topic,
                battleDurationSeconds=payload.durationSeconds,
                battleStartPage=payload.startPage,
                battleStartedAtMs=now,
                battleDeadlineAtMs=now + (payload.durationSeconds + 1800) * 1000,
                battleSessions={},
                battleResults={},
            )
            tx.put(path, room)
            return self.room_metadata(room)

        return self.store.run(execute)

    @staticmethod
    def room_metadata(room):
        keys = (
            "code",
            "status",
            "hostId",
            "battleMemberIds",
            "battleMaterialId",
            "battleTopic",
            "battleDurationSeconds",
            "battleStartPage",
            "battleStartedAtMs",
            "battleDeadlineAtMs",
            "battleResults",
            "battleRpDeltas",
            "battleSettledAtMs",
        )
        return {key: room[key] for key in keys if key in room}

    @staticmethod
    def member_room(tx, code, uid):
        room = tx.get(f"rooms/{code}")
        if not room or uid not in room.get("battleMemberIds", []):
            fail(404, "room_not_found", "Ranked room not found.")
        return room

    def room_material(self, code, uid):
        def execute(tx):
            room = self.member_room(tx, code, uid)
            return room["battleMaterialId"], self.material(tx, room["battleMaterialId"], uid, room)

        material_id, meta = self.store.run(execute)
        return self.blobs.original(material_id), meta["contentType"]

    def member_session(self, code, payload, uid):
        now = self.clock()

        def execute(tx):
            room = self.member_room(tx, code, uid)
            previous = room["battleSessions"].get(uid)
            if previous and previous != payload.sessionId:
                fail(409, "member_session_exists", "This member already has a battle session.")
            start = StartRequest(
                **payload.model_dump(),
                materialId=room["battleMaterialId"],
                topic=room["battleTopic"],
                durationSeconds=room["battleDurationSeconds"],
                startPage=room["battleStartPage"],
            )
            if not previous:
                self._check_battle_deadline(room, now)
                if now + room["battleDurationSeconds"] * 1000 > room["battleDeadlineAtMs"]:
                    fail(409, "battle_start_expired", "Too late to complete the committed battle duration.")
            result = self._new_session(tx, start, uid, now, room_code=code)
            room["battleSessions"][uid] = payload.sessionId
            tx.put(f"rooms/{code}", room)
            return result

        return self.store.run(execute)

    def _settle(self, tx, room, now):
        if room.get("battleSettledAtMs") is not None:
            return
        results = room["battleResults"]
        if now > room["battleDeadlineAtMs"]:
            for uid in room["battleMemberIds"]:
                if uid not in results:
                    # Expired members are forfeited atomically; no unverified XP is awarded.
                    sid = room["battleSessions"].get(uid)
                    if sid:
                        session = require_session(tx, sid, uid)
                        observe(session, min(now, room["battleDeadlineAtMs"]))
                        profile = tx.get(user_path(uid))
                        if profile is None:
                            fail(409, "profile_required", "A member profile is unavailable.")
                        record = award(profile, session, now, True, fast=self.settings.fast_sessions)
                        session.update(status="finished", pendingCheckpoint=None, result=record)
                        tx.put(session_path(sid), session)
                        tx.put(f"users/{uid}/sessions/{sid}", record)
                        tx.put(user_path(uid), profile)
                        tx.put(f"backendUsers/{uid}", {"activeSessionId": None})
                    results[uid] = {"sessionId": sid, "dawgScore": 0, "abandoned": True}
        if any(uid not in results for uid in room["battleMemberIds"]):
            return
        deltas = pairwise_rp({uid: results[uid]["dawgScore"] for uid in room["battleMemberIds"]})
        for uid, delta in deltas.items():
            profile = tx.get(user_path(uid))
            if profile is None:
                fail(409, "profile_required", "A member profile is unavailable.")
            profile.update(rp=profile.get("rp", 0) + delta, battlesPlayed=profile.get("battlesPlayed", 0) + 1)
            tx.put(user_path(uid), profile)
        room.update(status="finished", battleRpDeltas=deltas, battleSettledAtMs=now)

    def settle_room(self, code, uid):
        now = self.clock()

        def execute(tx):
            room = self.member_room(tx, code, uid)
            self._settle(tx, room, now)
            tx.put(f"rooms/{code}", room)
            return self.room_metadata(room)

        return self.store.run(execute)
