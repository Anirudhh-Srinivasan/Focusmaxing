import copy
import json
from unittest.mock import Mock

import pytest
from google.api_core.exceptions import Aborted
from google.auth.credentials import AnonymousCredentials
from google.cloud import firestore
from google.cloud.firestore_v1 import _helpers, types

from persistence import FirebaseBlobs, FirestoreStore


class FirestoreWire:
    """Mock only Google RPC transport; use the real SDK protobufs and transaction retry runner."""

    def __init__(self, db):
        self.db = db
        self.docs = {}
        self.commits = []
        self.attempts = 0
        self.abort_once = False
        self.read_kwargs = []

    def name(self, path):
        return f"{self.db._database_string}/documents/{path}"

    def begin_transaction(self, **kwargs):
        self.attempts += 1
        return types.BeginTransactionResponse(transaction=f"transaction-{self.attempts}".encode())

    def batch_get_documents(self, request, **kwargs):
        self.read_kwargs.append(kwargs)
        for name in request["documents"]:
            if name in self.docs:
                yield types.BatchGetDocumentsResponse(
                    found=types.Document(name=name, fields=_helpers.encode_dict(self.docs[name]))
                )
            else:
                yield types.BatchGetDocumentsResponse(missing=name)

    def run_query(self, request, **kwargs):
        self.read_kwargs.append(kwargs)
        query = request["structured_query"]
        root = request["parent"] + "/" + query.from_[0].collection_id + "/"
        count = 0
        for name, doc in sorted(self.docs.items()):
            if name.startswith(root) and "/" not in name[len(root) :]:
                yield types.RunQueryResponse(
                    document=types.Document(name=name, fields=_helpers.encode_dict(doc))
                )
                count += 1
                if count == query.limit:
                    break

    def commit(self, request, **kwargs):
        self.commits.append(copy.deepcopy(request))
        if self.abort_once:
            self.abort_once = False
            raise Aborted("simulated concurrent edit")
        working = copy.deepcopy(self.docs)
        for write in request["writes"]:
            working[write.update.name] = _helpers.decode_dict(write.update.fields, self.db)
        self.docs = working
        return types.CommitResponse()

    def rollback(self, **kwargs):
        pass


@pytest.fixture
def wire_store():
    db = firestore.Client(project="test-project", credentials=AnonymousCredentials())
    wire = FirestoreWire(db)
    db._firestore_api_internal = wire
    return FirestoreStore(db), wire


def test_real_firestore_adapter_atomic_buffered_reads_and_retry(wire_store):
    store, wire = wire_store
    wire.docs[wire.name("users/alice")] = {"xp": 990}
    wire.docs[wire.name("rooms/ABC123/players/alice")] = {"uid": "alice"}
    wire.docs[wire.name("rooms/ABC123/players/bob")] = {"uid": "bob"}
    wire.abort_once = True

    def award(tx):
        profile = tx.get("users/alice")
        profile["xp"] += 10
        tx.put("users/alice", profile)
        assert tx.get("users/alice")["xp"] == 1000  # buffered read-your-write
        # A query after a *buffered* write remains valid: the SDK has not written yet.
        assert [uid for uid, _ in tx.collection("rooms/ABC123/players", 4)] == ["alice", "bob"]
        assert tx.get("users/alice/sessions/id") is None
        tx.put("users/alice/sessions/id", {"totalPoints": 10})
        return profile

    assert store.run(award) == {"xp": 1000}
    assert wire.attempts == 2 and len(wire.commits) == 2
    assert wire.docs[wire.name("users/alice")] == {"xp": 1000}
    assert wire.docs[wire.name("users/alice/sessions/id")] == {"totalPoints": 10}
    assert all(len(commit["writes"]) == 2 and commit["transaction"] for commit in wire.commits)
    assert all(options["timeout"] == 10 for options in wire.read_kwargs)


def test_firestore_callback_failure_has_no_writes(wire_store):
    store, wire = wire_store

    def failed(tx):
        tx.put("users/alice", {"xp": 9999999})
        raise RuntimeError("domain failure")

    with pytest.raises(RuntimeError):
        store.run(failed)
    assert not wire.commits and not wire.docs


def test_firestore_service_start_checkpoint_finish_on_real_sdk(harness, wire_store):
    from service import StudyService

    store, wire = wire_store
    for path, value in harness.store.docs.items():
        wire.docs[wire.name(path)] = copy.deepcopy(value)
    service = StudyService(store, harness.blobs, harness.settings, harness.grader, harness.clock)
    payload = harness.start_payload()
    service.start(payload, "alice")
    harness.clock.advance(1500)
    service.checkpoint(harness.checkpoint_payload(payload.sessionId), "alice")
    result = service.finish(payload.sessionId, "alice", False)
    assert result["xpAfter"] == 1000
    assert service.finish(payload.sessionId, "alice", False) == result
    assert wire.docs[wire.name("users/alice")]["sessionsPlayed"] == 1
    assert wire.docs[wire.name(f"users/alice/sessions/{payload.sessionId}")] == result


class Bucket:
    def __init__(self):
        self.objects = {}
        self.calls = []
        self.fail_parsed = False

    def blob(self, path):
        bucket = self

        class Blob:
            def upload_from_string(self, data, **kwargs):
                bucket.calls.append((path, kwargs))
                if bucket.fail_parsed and path.endswith("parsed.json"):
                    raise RuntimeError("storage failure")
                assert kwargs["if_generation_match"] == 0
                bucket.objects[path] = data

            def download_as_bytes(self, **kwargs):
                assert kwargs["timeout"] == 10
                return bucket.objects[path]

            def delete(self, **kwargs):
                bucket.objects.pop(path, None)

        return Blob()

    def reload(self, **kwargs):
        pass


def test_firebase_blob_paths_and_new_worker_readback():
    bucket = Bucket()
    left, right = FirebaseBlobs(bucket), FirebaseBlobs(bucket)
    left.put("uuid", b"original", ["page one", "page two"], "text/plain")
    assert set(bucket.objects) == {"backend/materials/uuid/original", "backend/materials/uuid/parsed.json"}
    assert right.original("uuid") == b"original"
    assert right.pages("uuid") == ["page one", "page two"]
    assert json.loads(bucket.objects["backend/materials/uuid/parsed.json"]) == ["page one", "page two"]
    assert bucket.calls[0][1]["content_type"] == "text/plain"


def test_partial_storage_upload_cleanup():
    bucket = Bucket()
    bucket.fail_parsed = True
    with pytest.raises(RuntimeError):
        FirebaseBlobs(bucket).put("uuid", b"original", ["page"], "text/plain")
    assert not bucket.objects


def test_storage_error_never_falls_back_to_memory():
    bucket = Mock()
    bucket.blob.return_value.download_as_bytes.side_effect = RuntimeError("offline")
    with pytest.raises(RuntimeError):
        FirebaseBlobs(bucket).pages("uuid")


def test_ranked_settlement_retries_on_real_firestore_sdk(harness, wire_store):
    from test_rooms import seed_room

    from models import MemberSessionRequest
    from service import StudyService

    start = seed_room(harness)
    store, wire = wire_store
    for path, value in harness.store.docs.items():
        wire.docs[wire.name(path)] = copy.deepcopy(value)
    service = StudyService(store, harness.blobs, harness.settings, harness.grader, harness.clock)
    service.start_room("ABC123", start, "alice")
    left, right = harness.start_payload(), harness.start_payload()
    for uid, payload in (("alice", left), ("bob", right)):
        service.member_session(
            "ABC123",
            MemberSessionRequest(
                sessionId=payload.sessionId, localMaterialId="local", materialName="shared.txt"
            ),
            uid,
        )
    harness.clock.advance(1500)
    service.checkpoint(harness.checkpoint_payload(left.sessionId), "alice")
    service.finish(left.sessionId, "alice", False)
    wire.abort_once = True
    service.finish(right.sessionId, "bob", True)
    assert wire.docs[wire.name("rooms/ABC123")]["battleRpDeltas"] == {"alice": 9, "bob": -9}
    assert wire.docs[wire.name("users/alice")]["battlesPlayed"] == 1
    assert wire.docs[wire.name("users/bob")]["battlesPlayed"] == 1
    last_writes = {write.update.name for write in wire.commits[-1]["writes"]}
    assert {
        wire.name("users/alice"),
        wire.name("users/bob"),
        wire.name("rooms/ABC123"),
        wire.name(f"users/bob/sessions/{right.sessionId}"),
    } <= last_writes


def test_maximum_unicode_checkpoint_state_fits_firestore_document_limit(harness):
    from models import GradeResponse
    from service import MAX_CHECKPOINTS

    material = harness.read("backendMaterials/material")
    material.update(pageCount=300, pageWordCounts=[1000] * 300)
    harness.write("backendMaterials/material", material)
    harness.blobs.put("material", b"original", ["word " * 1000] * 300, "application/pdf")
    harness.grader.grade = GradeResponse(
        recallScore=100,
        feedback="🐶" * 599 + ".",
        keyPointsMissed=["🐶" * 300] * 5,
        pagesReflected=list(range(1, 61)),
    )
    payload = harness.start_payload(durationSeconds=5400)
    harness.svc.start(payload, "alice")
    for index in range(MAX_CHECKPOINTS):
        harness.clock.advance(150)
        harness.svc.checkpoint(
            harness.checkpoint_payload(payload.sessionId, f"checkpoint-{index}", toPage=60), "alice"
        )
        harness.svc.transition(payload.sessionId, "alice", False)
    harness.svc.finish(payload.sessionId, "alice", True)
    state = harness.read(f"backendSessions/{payload.sessionId}")
    document = types.Document(
        name="projects/test/databases/(default)/documents/backendSessions/uuid",
        fields=_helpers.encode_dict(state),
    )
    # Include terminal result, raw segments, 300-page word counts and maximum
    # four-byte Unicode feedback/missed points. Leave headroom below 1 MiB.
    assert document._pb.ByteSize() < 900_000
