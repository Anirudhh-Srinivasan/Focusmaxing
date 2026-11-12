import uuid
from dataclasses import dataclass

import pytest
from fastapi.testclient import TestClient

from config import Settings
from main import create_app
from models import GradeResponse, ScoreRequest, StartRequest
from persistence import MemoryBlobs, MemoryStore
from service import StudyService

SUMMARY = "The material explains how cells use energy through a sequence of chemical reactions involving enzymes and nutrients."


class Clock:
    def __init__(self):
        self.now = 1_800_000_000_000

    def __call__(self):
        return self.now

    def advance(self, seconds):
        self.now += seconds * 1000


class Grader:
    def __init__(self):
        self.calls = []
        self.grade = GradeResponse(recallScore=80, feedback="Good coverage.", pagesReflected=[1, 2])

    def __call__(self, pages, from_page, summary):
        self.calls.append((pages, from_page, summary))
        return self.grade


@dataclass
class Harness:
    store: MemoryStore
    blobs: MemoryBlobs
    clock: Clock
    grader: Grader
    settings: Settings
    svc: StudyService

    def read(self, path):
        return self.store.run(lambda tx: tx.get(path))

    def write(self, path, value):
        self.store.run(lambda tx: tx.put(path, value))

    def start_payload(self, **overrides):
        return StartRequest(
            **{
                **dict(
                    sessionId=str(uuid.uuid4()),
                    materialId="material",
                    materialName="notes.txt",
                    topic="Biology",
                    durationSeconds=1500,
                    startPage=1,
                    localMaterialId="local-notes",
                ),
                **overrides,
            }
        )

    def checkpoint_payload(self, sid=None, checkpoint_id="checkpoint-1", **overrides):
        return ScoreRequest(
            **{
                **dict(
                    materialId="material",
                    fromPage=1,
                    toPage=2,
                    summary=SUMMARY,
                    sessionId=sid,
                    checkpointId=checkpoint_id if sid else None,
                ),
                **overrides,
            }
        )


@pytest.fixture
def harness():
    store, blobs, clock, grader = MemoryStore(), MemoryBlobs(), Clock(), Grader()
    settings = Settings(environment="test", dev_auth=True, store_backend="memory")
    svc = StudyService(store, blobs, settings, grader, clock)
    result = Harness(store, blobs, clock, grader, settings, svc)
    for uid in ("alice", "bob", "charlie", "outsider"):
        result.write(f"users/{uid}", {"uid": uid, "username": uid, "isGuest": False, "xp": 990, "rp": 0})
    pages = ["alpha " * 300, "beta " * 300]
    blobs.put("material", b"original study notes", pages, "text/plain")
    result.write(
        "backendMaterials/material",
        {
            "ownerUid": "alice",
            "pageCount": 2,
            "pageWordCounts": [300, 300],
            "topic": "Biology",
            "createdAtMs": clock(),
            "contentType": "text/plain",
        },
    )
    return result


@pytest.fixture
def client(harness):
    app = create_app(
        harness.settings, store=harness.store, blobs=harness.blobs, grader=harness.grader, clock=harness.clock
    )
    with TestClient(app, headers={"X-Dev-User": "alice"}) as client:
        yield client
