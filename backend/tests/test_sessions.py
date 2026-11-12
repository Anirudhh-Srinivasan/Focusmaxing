import uuid
from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace
from threading import Event

import pytest
from fastapi import HTTPException
from fastapi.testclient import TestClient

from main import create_app
from models import GradeResponse, ScoreRequest, StartRequest
from scoring import RANKS, rank_for_xp, segment_score
from service import StudyService

SEGMENT_FIELDS = {
    "fromPage",
    "toPage",
    "pagesCovered",
    "wordsCovered",
    "activeSeconds",
    "recallScore",
    "paceWpm",
    "interruptions",
    "points",
    "pagesReflected",
    "pageWordCounts",
    "cappedWords",
    "recallFactor",
    "focusFactor",
    "feedback",
    "keyPointsMissed",
    "didNotCoverAnything",
}
SESSION_FIELDS = {
    "sessionId",
    "topic",
    "materialId",
    "materialName",
    "startedAtMs",
    "endedAtMs",
    "durationSeconds",
    "activeSeconds",
    "startPage",
    "lastPageReached",
    "segments",
    "totalWordsCovered",
    "interruptions",
    "rawPoints",
    "totalPoints",
    "counted",
    "abandoned",
    "dateKey",
    "xpAfter",
    "rankAfter",
}


def test_active_session_discovery_is_owner_scoped_and_clears_after_finish(client, harness):
    assert client.get("/sessions/active").json() == {"session": None}
    payload = harness.start_payload()
    harness.svc.start(payload, "alice")
    response = client.get("/sessions/active")
    assert response.status_code == 200
    state = response.json()["session"]
    assert state["sessionId"] == payload.sessionId
    assert state["topic"] == "Biology"
    assert "segments" not in state and "checkpoints" not in state
    assert client.get("/sessions/active", headers={"X-Dev-User": "bob"}).json() == {"session": None}
    finished = client.post(f"/sessions/{state['sessionId']}/finish", json={"abandoned": True})
    assert finished.status_code == 200 and finished.json()["abandoned"]
    assert client.get("/sessions/active").json() == {"session": None}
    assert client.post("/sessions/start", json=harness.start_payload().model_dump()).status_code == 200


def test_full_authoritative_session_contract_and_restart(client, harness):
    payload = harness.start_payload()
    response = client.post("/sessions/start", json=payload.model_dump())
    assert response.status_code == 200, response.text
    assert response.json() == {"sessionId": payload.sessionId, "startedAtMs": harness.clock()}
    assert client.post("/sessions/start", json=payload.model_dump()).json() == response.json()
    harness.clock.advance(1500)
    grade = client.post("/checkpoint/score", json=harness.checkpoint_payload(payload.sessionId).model_dump())
    assert grade.status_code == 200, grade.text
    segment = grade.json()["segment"]
    assert set(segment) == SEGMENT_FIELDS
    assert segment["activeSeconds"] == 1500 and segment["wordsCovered"] == 600
    assert segment["points"] == 10
    assert client.post(f"/sessions/{payload.sessionId}/pause").json()["status"] == "paused"
    # A distinct application instance sees the same durable interfaces/state.
    app = create_app(
        harness.settings, store=harness.store, blobs=harness.blobs, grader=harness.grader, clock=harness.clock
    )
    with TestClient(app, headers={"X-Dev-User": "alice"}) as other:
        result = other.post(f"/sessions/{payload.sessionId}/finish", json={"abandoned": False})
        assert result.status_code == 200, result.text
        assert (
            other.post(f"/sessions/{payload.sessionId}/finish", json={"abandoned": True}).json()
            == result.json()
        )
    record = result.json()
    assert set(record) >= SESSION_FIELDS
    assert record["materialId"] == "local-notes" and record["durationSeconds"] == 1500
    assert record["totalPoints"] == 10 and record["xpAfter"] == 1000 and record["rankAfter"] == "Silver"
    assert record["completionScore"] == 100 and record["recallScore"] == 80
    assert record["consistencyScore"] == 100 and record["dawgScore"] == 94
    assert harness.read(f"users/alice/sessions/{payload.sessionId}") == record
    assert harness.read("users/alice")["sessionsPlayed"] == 1


def test_pause_resume_clock_and_interruptions(harness):
    payload = harness.start_payload()
    svc, clock = harness.svc, harness.clock
    svc.start(payload, "alice")
    clock.advance(100)
    paused = svc.transition(payload.sessionId, "alice", True)
    assert paused["activeSeconds"] == 100
    clock.advance(31)
    again = svc.transition(payload.sessionId, "alice", True)
    assert again["activeSeconds"] == 100 and again["interruptions"] == 1
    svc.transition(payload.sessionId, "alice", True)
    svc.transition(payload.sessionId, "alice", False)
    svc.transition(payload.sessionId, "alice", False)
    clock.advance(500)
    result = svc.finish(payload.sessionId, "alice", True)
    assert result["activeSeconds"] == 600 and result["interruptions"] == 1
    assert result["consistencyScore"] == 95


def test_checkpoint_pause_stays_until_explicit_resume(harness):
    payload = harness.start_payload()
    harness.svc.start(payload, "alice")
    harness.clock.advance(600)
    checkpoint = harness.checkpoint_payload(payload.sessionId)
    first = harness.svc.checkpoint(checkpoint, "alice")
    harness.clock.advance(200)
    assert harness.svc.checkpoint(checkpoint, "alice") == first
    assert len(harness.grader.calls) == 1
    with pytest.raises(HTTPException) as error:
        harness.svc.checkpoint(harness.checkpoint_payload(payload.sessionId, "new-id"), "alice")
    assert error.value.status_code == 409
    harness.svc.transition(payload.sessionId, "alice", False)
    harness.clock.advance(900)
    final = harness.svc.finish(payload.sessionId, "alice", False)
    assert final["activeSeconds"] == 1500
    assert final["recallScore"] == 32  # ungraded 900 seconds are zero recall


def test_no_content_checkpoint_never_calls_provider_and_can_be_replayed(harness):
    payload = harness.start_payload()
    harness.svc.start(payload, "alice")
    harness.clock.advance(600)
    checkpoint = harness.checkpoint_payload(payload.sessionId, nothingCovered=True, summary="")
    result = harness.svc.checkpoint(checkpoint, "alice")
    assert not harness.grader.calls
    assert result["segment"]["didNotCoverAnything"]
    assert (
        result["segment"]["pagesCovered"]
        == result["segment"]["wordsCovered"]
        == result["segment"]["points"]
        == 0
    )
    harness.svc.finish(payload.sessionId, "alice", True)
    assert harness.svc.checkpoint(checkpoint, "alice") == result


def test_checkpoint_filters_and_deduplicates_reflected_pages(harness):
    harness.grader.grade = GradeResponse(recallScore=100, feedback="Good.", pagesReflected=[1, 1, 3, 0, -1])
    payload = harness.start_payload()
    harness.svc.start(payload, "alice")
    harness.clock.advance(600)
    first = harness.svc.checkpoint(harness.checkpoint_payload(payload.sessionId), "alice")
    assert first["pagesReflected"] == [1] and first["wordsCovered"] == 300
    harness.svc.transition(payload.sessionId, "alice", False)
    harness.clock.advance(600)
    second = harness.svc.checkpoint(harness.checkpoint_payload(payload.sessionId, "second"), "alice")
    assert second["wordsCovered"] == 0 and second["segment"]["points"] == 0


@pytest.mark.parametrize(
    "update", [{"topic": "different"}, {"durationSeconds": 2700}, {"localMaterialId": "other"}]
)
def test_start_idempotency_conflicts(harness, update):
    payload = harness.start_payload()
    harness.svc.start(payload, "alice")
    with pytest.raises(HTTPException) as error:
        harness.svc.start(StartRequest(**{**payload.model_dump(), **update}), "alice")
    assert error.value.status_code == 409


def test_checkpoint_idempotency_conflict_and_material_mismatch(harness):
    payload = harness.start_payload()
    harness.svc.start(payload, "alice")
    harness.clock.advance(600)
    checkpoint = harness.checkpoint_payload(payload.sessionId)
    harness.svc.checkpoint(checkpoint, "alice")
    with pytest.raises(HTTPException) as error:
        harness.svc.checkpoint(ScoreRequest(**{**checkpoint.model_dump(), "nothingCovered": True}), "alice")
    assert error.value.status_code == 409
    with pytest.raises(HTTPException) as error:
        harness.svc.checkpoint(
            harness.checkpoint_payload(payload.sessionId, "other", materialId="different"), "alice"
        )
    assert error.value.status_code == 422


def test_authorization_for_session_and_material(client, harness):
    payload = harness.start_payload()
    assert client.post("/sessions/start", json=payload.model_dump()).status_code == 200
    for action in ("pause", "resume", "finish"):
        kwargs = {"json": {"abandoned": True}} if action == "finish" else {}
        assert (
            client.post(
                f"/sessions/{payload.sessionId}/{action}", headers={"X-Dev-User": "bob"}, **kwargs
            ).status_code
            == 404
        )
    checkpoint = harness.checkpoint_payload(payload.sessionId)
    assert (
        client.post(
            "/checkpoint/score", json=checkpoint.model_dump(), headers={"X-Dev-User": "bob"}
        ).status_code
        == 404
    )
    assert (
        client.post("/sessions/start", json=payload.model_dump(), headers={"X-Dev-User": "bob"}).status_code
        == 404
    )
    assert (
        client.post(
            "/checkpoint/score", json=harness.checkpoint_payload().model_dump(), headers={"X-Dev-User": "bob"}
        ).status_code
        == 404
    )


def test_unknown_score_xp_time_and_segment_fields_are_rejected(client, harness):
    payload = harness.start_payload().model_dump()
    for field in ("xp", "startedAtMs", "activeSeconds", "dawgScore", "segments", "totalPoints", "dateKey"):
        assert client.post("/sessions/start", json={**payload, field: 999999}).status_code == 422
    assert client.post("/sessions/start", json=payload).status_code == 200
    for body in (
        {"abandoned": False, "segments": []},
        {"abandoned": "false"},
        {"abandoned": False, "xp": 1000000},
    ):
        assert client.post(f"/sessions/{payload['sessionId']}/finish", json=body).status_code == 422


@pytest.mark.parametrize(
    "update",
    [
        {"summary": "short"},
        {"summary": "word " * 151},
        {"fromPage": 2, "toPage": 1},
        {"fromPage": 0},
        {"toPage": 61},
        {"checkpointId": "id-without-session"},
        {"sessionId": str(uuid.uuid4())},
        {"recallScore": 100},
    ],
)
def test_checkpoint_input_errors(client, harness, update):
    response = client.post("/checkpoint/score", json={**harness.checkpoint_payload().model_dump(), **update})
    assert response.status_code == 422


def test_out_of_bounds_profile_and_duration(harness):
    for payload, uid, expected in (
        (harness.start_payload(startPage=3), "alice", 422),
        (harness.start_payload(durationSeconds=121), "alice", 422),
    ):
        with pytest.raises(HTTPException) as error:
            harness.svc.start(payload, uid)
        assert error.value.status_code == expected
    profile = harness.read("users/alice")
    harness.store.docs.pop("users/alice")
    with pytest.raises(HTTPException) as error:
        harness.svc.start(harness.start_payload(), "alice")
    assert error.value.status_code == 409
    harness.write("users/alice", profile)
    prod = StudyService(
        harness.store,
        harness.blobs,
        replace(harness.settings, environment="production"),
        harness.grader,
        harness.clock,
    )
    with pytest.raises(HTTPException):
        prod.start(harness.start_payload(durationSeconds=120), "alice")


def test_finish_incomplete_and_clock_cap(harness):
    payload = harness.start_payload()
    harness.svc.start(payload, "alice")
    with pytest.raises(HTTPException) as error:
        harness.svc.finish(payload.sessionId, "alice", False)
    assert error.value.status_code == 409
    harness.clock.advance(8000)
    result = harness.svc.finish(payload.sessionId, "alice", False)
    assert result["activeSeconds"] == 1500
    with pytest.raises(HTTPException):
        harness.svc.transition(payload.sessionId, "alice", False)


def test_expired_session_can_be_abandoned(harness):
    payload = harness.start_payload()
    harness.svc.start(payload, "alice")
    harness.clock.advance(86401)
    with pytest.raises(HTTPException):
        harness.svc.transition(payload.sessionId, "alice", True)
    assert harness.svc.finish(payload.sessionId, "alice", True)["abandoned"]


def test_provider_failure_releases_reservation_and_retry_works(harness):
    payload = harness.start_payload()
    harness.svc.start(payload, "alice")
    harness.clock.advance(600)
    checkpoint = harness.checkpoint_payload(payload.sessionId)
    original = harness.svc.grader
    harness.svc.grader = lambda *_: (_ for _ in ()).throw(HTTPException(504, "timeout"))
    with pytest.raises(HTTPException):
        harness.svc.checkpoint(checkpoint, "alice")
    state = harness.read(f"backendSessions/{payload.sessionId}")
    assert state["status"] == "paused" and not state["segments"] and state["pendingCheckpoint"] is None
    harness.svc.grader = original
    assert harness.svc.checkpoint(checkpoint, "alice")["segment"]["activeSeconds"] == 600


def test_concurrent_start_finish_and_progression_exactly_once(harness):
    payload = harness.start_payload()
    with ThreadPoolExecutor(8) as pool:
        starts = list(pool.map(lambda _: harness.svc.start(payload, "alice"), range(16)))
    assert all(start == starts[0] for start in starts)
    harness.clock.advance(1500)
    harness.svc.checkpoint(harness.checkpoint_payload(payload.sessionId), "alice")
    with ThreadPoolExecutor(8) as pool:
        results = list(pool.map(lambda _: harness.svc.finish(payload.sessionId, "alice", False), range(16)))
    assert all(result == results[0] for result in results)
    assert harness.read("users/alice")["xp"] == 1000
    assert harness.read("users/alice")["sessionsPlayed"] == 1


def test_concurrent_checkpoint_lease_blocks_grade_and_transitions(harness):
    payload = harness.start_payload()
    harness.svc.start(payload, "alice")
    harness.clock.advance(600)
    checkpoint = harness.checkpoint_payload(payload.sessionId)
    entered, release = Event(), Event()

    def blocked(*_):
        entered.set()
        assert release.wait(5)
        return harness.grader.grade

    harness.svc.grader = blocked
    with ThreadPoolExecutor(2) as pool:
        future = pool.submit(harness.svc.checkpoint, checkpoint, "alice")
        assert entered.wait(5)
        try:
            for action in (
                lambda: harness.svc.checkpoint(checkpoint, "alice"),
                lambda: harness.svc.transition(payload.sessionId, "alice", False),
                lambda: harness.svc.finish(payload.sessionId, "alice", True),
            ):
                with pytest.raises(HTTPException) as error:
                    action()
                assert error.value.status_code == 409
        finally:
            release.set()
        assert future.result()["segment"]["activeSeconds"] == 600
    assert len(harness.read(f"backendSessions/{payload.sessionId}")["segments"]) == 1


def test_one_active_session_and_checkpoint_limit(harness, monkeypatch):
    import service

    payload = harness.start_payload()
    harness.svc.start(payload, "alice")
    with pytest.raises(HTTPException):
        harness.svc.start(harness.start_payload(), "alice")
    monkeypatch.setattr(service, "MAX_CHECKPOINTS", 0)
    harness.clock.advance(60)
    with pytest.raises(HTTPException) as error:
        harness.svc.checkpoint(harness.checkpoint_payload(payload.sessionId), "alice")
    assert error.value.detail["code"] == "checkpoint_limit"


@pytest.mark.parametrize(
    "words,seconds,recall,interruptions,expected",
    [
        (1000, 60, 100, 0, 8),
        (1000, 600, 44, 0, 0),
        (1000, 600, 45, 0, 9),
        (10_000, 600, 100, 20, 40),
        (100, 60, 100, 0, 2),
        (125, 600, 100, 0, 2),
    ],
)
def test_legacy_xp_vectors(words, seconds, recall, interruptions, expected):
    assert segment_score(words, seconds, recall, interruptions)["points"] == expected


@pytest.mark.parametrize("threshold,label", RANKS)
def test_existing_xp_thresholds(threshold, label):
    assert rank_for_xp(threshold) == label
    if threshold:
        assert rank_for_xp(threshold - 1) != label


def test_daily_cap_streak_and_short_abandonment(harness):
    from datetime import UTC, datetime, timedelta

    today = datetime.fromtimestamp(harness.clock() / 1000, UTC).date()
    profile = harness.read("users/alice")
    profile.update(
        soloPointsDate=str(today),
        soloPointsToday=597,
        lastCountedSessionDate=str(today - timedelta(days=1)),
        streak=3,
    )
    harness.write("users/alice", profile)
    payload = harness.start_payload()
    harness.svc.start(payload, "alice")
    harness.clock.advance(600)
    harness.svc.checkpoint(harness.checkpoint_payload(payload.sessionId), "alice")
    result = harness.svc.finish(payload.sessionId, "alice", True)
    assert result["counted"] and result["totalPoints"] == 3 and result["rawPoints"] == 10
    assert result["segments"][0]["points"] == 3 and harness.read("users/alice")["streak"] == 4
    short = harness.start_payload()
    harness.svc.start(short, "alice")
    harness.clock.advance(59)
    result = harness.svc.finish(short.sessionId, "alice", True)
    assert not result["counted"] and result["totalPoints"] == 0
    assert harness.read("users/alice")["sessionsPlayed"] == 1


def test_transaction_failure_rolls_back_finish(harness, monkeypatch):
    payload = harness.start_payload()
    harness.svc.start(payload, "alice")
    harness.clock.advance(1500)
    harness.svc.checkpoint(harness.checkpoint_payload(payload.sessionId), "alice")
    from persistence import MemoryTransaction

    original = MemoryTransaction.put

    def fail_history(tx, path, value):
        if "/sessions/" in path:
            raise RuntimeError("persistence failed")
        return original(tx, path, value)

    with monkeypatch.context() as patch:
        patch.setattr(MemoryTransaction, "put", fail_history)
        with pytest.raises(RuntimeError):
            harness.svc.finish(payload.sessionId, "alice", False)
    assert harness.read("users/alice")["xp"] == 990
    assert harness.read(f"backendSessions/{payload.sessionId}")["status"] == "paused"
    assert harness.svc.finish(payload.sessionId, "alice", False)["xpAfter"] == 1000


def test_expired_grading_lease_replacement_commits_only_one_receipt(harness):
    payload = harness.start_payload()
    harness.svc.start(payload, "alice")
    harness.clock.advance(600)
    checkpoint = harness.checkpoint_payload(payload.sessionId)
    entered, release = Event(), Event()

    def blocked(*_):
        entered.set()
        assert release.wait(5)
        return harness.grader.grade

    original = harness.svc.grader
    harness.svc.grader = blocked
    with ThreadPoolExecutor(2) as pool:
        stale = pool.submit(harness.svc.checkpoint, checkpoint, "alice")
        assert entered.wait(5)
        try:
            harness.clock.advance(121)
            harness.svc.grader = original
            replacement = harness.svc.checkpoint(checkpoint, "alice")
        finally:
            release.set()
        assert stale.result() == replacement
    assert len(harness.read(f"backendSessions/{payload.sessionId}")["segments"]) == 1
    assert replacement["segment"]["activeSeconds"] == 600


def test_expired_grading_lease_can_be_abandoned_without_late_grade_commit(harness):
    payload = harness.start_payload()
    harness.svc.start(payload, "alice")
    harness.clock.advance(600)
    checkpoint = harness.checkpoint_payload(payload.sessionId)
    entered, release = Event(), Event()

    def blocked(*_):
        entered.set()
        assert release.wait(5)
        return harness.grader.grade

    harness.svc.grader = blocked
    with ThreadPoolExecutor(2) as pool:
        stale = pool.submit(harness.svc.checkpoint, checkpoint, "alice")
        assert entered.wait(5)
        try:
            harness.clock.advance(121)
            result = harness.svc.finish(payload.sessionId, "alice", True)
        finally:
            release.set()
        with pytest.raises(HTTPException) as error:
            stale.result()
        assert error.value.status_code == 409
    assert result["totalPoints"] == 0 and result["segments"] == []
    assert harness.read("users/alice")["xp"] == 990


def test_production_minimum_counted_time_and_utc_daily_rollover(harness):
    from datetime import UTC, datetime, timedelta

    service = StudyService(
        harness.store,
        harness.blobs,
        replace(harness.settings, environment="production"),
        harness.grader,
        harness.clock,
    )
    today = datetime.fromtimestamp(harness.clock() / 1000, UTC).date()
    profile = harness.read("users/alice")
    profile.update(
        soloPointsDate=str(today - timedelta(days=1)),
        soloPointsToday=600,
        lastCountedSessionDate=str(today - timedelta(days=2)),
        streak=10,
    )
    harness.write("users/alice", profile)
    short = harness.start_payload()
    service.start(short, "alice")
    harness.clock.advance(599)
    service.checkpoint(harness.checkpoint_payload(short.sessionId), "alice")
    result = service.finish(short.sessionId, "alice", True)
    assert not result["counted"] and result["totalPoints"] == 0
    full = harness.start_payload()
    service.start(full, "alice")
    harness.clock.advance(600)
    service.checkpoint(harness.checkpoint_payload(full.sessionId), "alice")
    result = service.finish(full.sessionId, "alice", True)
    assert result["totalPoints"] == 10 and harness.read("users/alice")["streak"] == 1
    assert harness.read("users/alice")["soloPointsToday"] == 10
