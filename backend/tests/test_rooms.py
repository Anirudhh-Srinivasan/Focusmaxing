import uuid
from concurrent.futures import ThreadPoolExecutor

import pytest
from fastapi import HTTPException

from models import MemberSessionRequest, RoomStartRequest
from scoring import pairwise_rp


def seed_room(harness, members=("alice", "bob")):
    harness.write(
        "rooms/ABC123",
        {
            "code": "ABC123",
            "hostId": "alice",
            "status": "waiting",
            "capacity": 3,
            "playerCount": len(members),
            "name": "Study",
        },
    )
    for uid in members:
        harness.write(f"rooms/ABC123/players/{uid}", {"uid": uid})
    return RoomStartRequest(materialId="material", topic="Shared biology", durationSeconds=1500, startPage=1)


def member_payload():
    return MemberSessionRequest(
        sessionId=str(uuid.uuid4()), localMaterialId="downloaded-notes", materialName="shared.txt"
    )


def test_host_start_freezes_settings_and_members(client, harness):
    payload = seed_room(harness)
    assert (
        client.post(
            "/rooms/ABC123/start", headers={"X-Dev-User": "bob"}, json=payload.model_dump()
        ).status_code
        == 403
    )
    response = client.post("/rooms/ABC123/start", json=payload.model_dump())
    assert response.status_code == 200, response.text
    room = response.json()
    assert room["status"] == "studying" and room["battleMemberIds"] == ["alice", "bob"]
    assert room["battleMaterialId"] == "material" and room["battleStartPage"] == 1
    assert client.post("/rooms/ABC123/start", json=payload.model_dump()).json() == room
    assert (
        client.post("/rooms/ABC123/start", json={**payload.model_dump(), "topic": "changed"}).status_code
        == 409
    )
    assert harness.read("rooms/ABC123/players/bob") == {"uid": "bob"}  # listener membership untouched


@pytest.mark.parametrize("members", [("alice",), ("alice", "bob", "charlie", "outsider"), ("bob", "charlie")])
def test_ranked_room_member_bounds(harness, members):
    payload = seed_room(harness, members)
    with pytest.raises(HTTPException) as error:
        harness.svc.start_room("ABC123", payload, "alice")
    assert error.value.status_code == 409
    assert harness.read("rooms/ABC123")["status"] == "waiting"


def test_guest_missing_profile_bad_count_and_nonwaiting_rejected(harness):
    payload = seed_room(harness)
    bob = harness.read("users/bob")
    harness.write("users/bob", {**bob, "isGuest": True})
    with pytest.raises(HTTPException) as error:
        harness.svc.start_room("ABC123", payload, "alice")
    assert error.value.status_code == 403
    harness.write("users/bob", bob)
    room = harness.read("rooms/ABC123")
    for update in ({"playerCount": 3}, {"status": "studying"}, {"capacity": 1}, {"capacity": "3"}):
        harness.write("rooms/ABC123", {**room, **update})
        with pytest.raises(HTTPException):
            harness.svc.start_room("ABC123", payload, "alice")


def test_shared_original_and_session_permissions(client, harness):
    payload = seed_room(harness)
    harness.svc.start_room("ABC123", payload, "alice")
    harness.write("rooms/ABC123/players/outsider", {"uid": "outsider"})  # never grants frozen access
    response = client.get("/rooms/ABC123/material", headers={"X-Dev-User": "bob"})
    assert response.status_code == 200 and response.content == b"original study notes"
    assert response.headers["content-type"].startswith("text/plain")
    assert client.get("/rooms/ABC123/material", headers={"X-Dev-User": "outsider"}).status_code == 404
    member = member_payload()
    assert (
        client.post(
            "/rooms/ABC123/sessions", json=member.model_dump(), headers={"X-Dev-User": "outsider"}
        ).status_code
        == 404
    )
    response = client.post("/rooms/ABC123/sessions", json=member.model_dump(), headers={"X-Dev-User": "bob"})
    assert response.status_code == 200, response.text
    saved = harness.read(f"backendSessions/{member.sessionId}")
    assert (
        saved["materialId"] == "material"
        and saved["durationSeconds"] == 1500
        and saved["topic"] == "Shared biology"
    )
    assert (
        client.post("/rooms/ABC123/sessions", json=member.model_dump(), headers={"X-Dev-User": "bob"}).json()
        == response.json()
    )
    assert (
        client.post(
            "/rooms/ABC123/sessions", json=member_payload().model_dump(), headers={"X-Dev-User": "bob"}
        ).status_code
        == 409
    )
    harness.clock.advance(1500)
    checkpoint = harness.checkpoint_payload(member.sessionId)
    grade = client.post("/checkpoint/score", json=checkpoint.model_dump(), headers={"X-Dev-User": "bob"})
    assert grade.status_code == 200 and grade.json()["segment"]["points"] == 10


def test_atomic_final_settlement_concurrent_and_replayed(harness):
    settings = seed_room(harness, ("alice", "bob", "charlie"))
    harness.svc.start_room("ABC123", settings, "alice")
    sessions = {uid: member_payload() for uid in ("alice", "bob", "charlie")}
    for uid, payload in sessions.items():
        harness.svc.member_session("ABC123", payload, uid)
    harness.clock.advance(1500)
    for uid in ("alice", "bob"):
        harness.svc.checkpoint(harness.checkpoint_payload(sessions[uid].sessionId), uid)
    harness.svc.finish(sessions["alice"].sessionId, "alice", False)
    assert harness.read("rooms/ABC123")["status"] == "studying"
    assert harness.read("users/alice").get("battlesPlayed", 0) == 0
    with ThreadPoolExecutor(4) as pool:
        futures = [
            pool.submit(harness.svc.finish, sessions[uid].sessionId, uid, uid == "charlie")
            for uid in ("bob", "charlie", "bob", "charlie")
        ]
        for future in futures:
            future.result()
    room = harness.read("rooms/ABC123")
    assert room["status"] == "finished" and sum(room["battleRpDeltas"].values()) == 0
    assert room["battleRpDeltas"] == {"alice": 9, "bob": 9, "charlie": -18}
    for uid in sessions:
        assert harness.read(f"users/{uid}")["battlesPlayed"] == 1
        assert harness.read(f"users/{uid}")["rp"] == room["battleRpDeltas"][uid]
    harness.svc.settle_room("ABC123", "bob")
    assert harness.read("rooms/ABC123") == room


def test_deadline_settlement_forfeits_started_and_absent_members(harness):
    settings = seed_room(harness, ("alice", "bob", "charlie"))
    harness.svc.start_room("ABC123", settings, "alice")
    left, right = member_payload(), member_payload()
    harness.svc.member_session("ABC123", left, "alice")
    harness.svc.member_session("ABC123", right, "bob")
    harness.clock.advance(1500)
    harness.svc.checkpoint(harness.checkpoint_payload(left.sessionId), "alice")
    harness.svc.finish(left.sessionId, "alice", False)
    assert harness.svc.settle_room("ABC123", "alice")["status"] == "studying"
    harness.clock.advance(1801)
    settled = harness.svc.settle_room("ABC123", "alice")
    assert settled["status"] == "finished"
    assert settled["battleResults"]["bob"]["abandoned"] and settled["battleResults"]["charlie"]["abandoned"]
    assert harness.read(f"users/bob/sessions/{right.sessionId}")["abandoned"]
    assert harness.svc.finish(right.sessionId, "bob", False)["abandoned"]
    assert harness.read("backendUsers/bob")["activeSessionId"] is None


def test_late_finish_is_forfeit_and_late_start_rejected(harness):
    payload = seed_room(harness)
    harness.svc.start_room("ABC123", payload, "alice")
    session = member_payload()
    harness.svc.member_session("ABC123", session, "alice")
    harness.clock.advance(1801)
    with pytest.raises(HTTPException):
        harness.svc.member_session("ABC123", member_payload(), "bob")
    harness.clock.advance(1500)
    result = harness.svc.finish(session.sessionId, "alice", False)
    assert result["abandoned"]
    assert harness.read("rooms/ABC123")["battleResults"]["alice"]["dawgScore"] == 0


@pytest.mark.parametrize(
    "scores,expected",
    [
        ({"a": 100, "b": 0}, {"a": 10, "b": -10}),
        ({"a": 90, "b": 50, "c": 10}, {"a": 12, "b": 0, "c": -12}),
        ({"a": 50, "b": 50, "c": 50}, {"a": 0, "b": 0, "c": 0}),
        ({"a": 95, "b": 0}, {"a": 10, "b": -10}),
    ],
)
def test_transparent_pairwise_policy(scores, expected):
    assert pairwise_rp(scores) == expected
    assert sum(pairwise_rp(scores).values()) == 0


def test_settlement_rolls_back_all_profiles_on_missing_member(harness):
    settings = seed_room(harness)
    harness.svc.start_room("ABC123", settings, "alice")
    harness.clock.advance(3301)
    harness.store.docs.pop("users/bob")
    with pytest.raises(HTTPException):
        harness.svc.settle_room("ABC123", "alice")
    assert harness.read("rooms/ABC123")["status"] == "studying"
    assert harness.read("users/alice").get("battlesPlayed", 0) == 0
