from maintenance import settle_candidates
from models import RoomStartRequest


def overdue_room(harness):
    room = {"hostId": "alice", "status": "waiting", "capacity": 3, "playerCount": 2}
    harness.write("rooms/ABC123", room)
    for uid in ("alice", "bob"):
        harness.write(f"rooms/ABC123/players/{uid}", {"uid": uid})
    harness.svc.start_room(
        "ABC123",
        RoomStartRequest(materialId="material", topic="Cells", durationSeconds=1500, startPage=1),
        "alice",
    )
    harness.clock.advance(3301)
    return harness.read("rooms/ABC123")


def test_dry_run_never_awards_or_forfeits(harness):
    room = overdue_room(harness)
    counts = settle_candidates(harness.svc, [("ABC123", room)])
    assert counts == {"scanned": 1, "eligible": 1, "settled": 0, "failed": 0}
    assert harness.read("rooms/ABC123")["status"] == "studying"
    assert harness.read("users/alice").get("battlesPlayed", 0) == 0


def test_scheduled_deadline_settlement_is_idempotent(harness):
    room = overdue_room(harness)
    counts = settle_candidates(harness.svc, [("ABC123", room)], apply=True)
    assert counts["settled"] == 1 and counts["failed"] == 0
    counts = settle_candidates(harness.svc, [("ABC123", room)], apply=True)
    assert counts["settled"] == 1  # A stale candidate can be safely replayed.
    assert harness.read("users/alice")["battlesPlayed"] == 1
    assert harness.read("users/bob")["battlesPlayed"] == 1


def test_nonexpired_or_finished_rooms_are_never_changed(harness):
    candidates = [
        ("ABC123", {"status": "finished"}),
        (
            "DEF456",
            {"status": "studying", "battleDeadlineAtMs": harness.clock() + 1, "battleMemberIds": ["alice"]},
        ),
    ]
    assert settle_candidates(harness.svc, candidates, apply=True) == {
        "scanned": 2,
        "eligible": 0,
        "settled": 0,
        "failed": 0,
    }


def test_failure_is_counted_without_stopping_other_candidates(harness):
    room = overdue_room(harness)
    counts = settle_candidates(harness.svc, [("MISSING", room), ("ABC123", room)], apply=True)
    assert counts == {"scanned": 2, "eligible": 2, "settled": 1, "failed": 1}
