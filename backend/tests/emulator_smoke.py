"""Real Firestore/Storage SDK smoke, only against a guarded demo emulator project.

Run under Firebase emulators:exec, not the ordinary isolated pytest suite. Only
authentication and the paid AI response are injected; persistence is not mocked.
"""

import hashlib
import os
import uuid
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass

from fastapi.testclient import TestClient
from google.api_core.exceptions import NotFound
from google.auth.credentials import AnonymousCredentials
from google.cloud import firestore, storage

from config import Settings
from main import create_app
from models import GradeResponse
from persistence import FirebaseBlobs, FirestoreStore

PROJECT = "demo-focusmaxxing-security"


@dataclass
class Clock:
    now: int = 1_800_000_000_000

    def __call__(self):
        return self.now


def run():
    for key in ("FIRESTORE_EMULATOR_HOST", "FIREBASE_STORAGE_EMULATOR_HOST"):
        value = os.environ.get(key, "")
        if not value.startswith(("127.0.0.1:", "localhost:")):
            raise RuntimeError(f"{key} must point to a local emulator")
    os.environ["STORAGE_EMULATOR_HOST"] = "http://" + os.environ["FIREBASE_STORAGE_EMULATOR_HOST"]
    credentials = AnonymousCredentials()
    db = firestore.Client(project=PROJECT, credentials=credentials)
    storage_client = storage.Client(project=PROJECT, credentials=credentials)
    bucket = storage_client.bucket(f"{PROJECT}.appspot.com")
    # The Storage emulator accepts its explicit owner credential, never real keys.
    storage_client._http.headers["Authorization"] = "Bearer owner"
    store, blobs, clock = FirestoreStore(db), FirebaseBlobs(bucket), Clock()
    prefix = uuid.uuid4().hex[:12]
    alice, bob = f"a-{prefix}", f"b-{prefix}"
    for uid in (alice, bob):
        store.run(
            lambda tx, uid=uid: tx.put(f"users/{uid}", {"username": uid, "isGuest": False, "xp": 0, "rp": 0})
        )
    settings = Settings(environment="test", store_backend="firebase")
    app = create_app(
        settings,
        store=store,
        blobs=blobs,
        clock=clock,
        verifier=lambda token: {"uid": token},
        grader=lambda *_: GradeResponse(recallScore=80, feedback="Good coverage.", pagesReflected=[1]),
    )
    with TestClient(app, headers={"Authorization": f"Bearer {alice}"}) as client:
        original = ("Cells use energy and nutrients. " * 60).encode()
        upload = client.post(
            "/materials", data={"topic": "Cells"}, files={"file": ("notes.txt", original, "text/plain")}
        )
        assert upload.status_code == 200, upload.text
        material = upload.json()["materialId"]
        code = prefix[:6].upper()
        room = {
            "code": code,
            "hostId": alice,
            "status": "waiting",
            "capacity": 3,
            "playerCount": 2,
            "isPublic": False,
            "name": "Emulator battle",
        }
        store.run(lambda tx: tx.put(f"rooms/{code}", room))
        for uid in (alice, bob):
            store.run(lambda tx, uid=uid: tx.put(f"rooms/{code}/players/{uid}", {"uid": uid}))
        started = client.post(
            f"/rooms/{code}/start",
            json={"materialId": material, "topic": "Cells", "durationSeconds": 1500, "startPage": 1},
        )
        assert started.status_code == 200, started.text
        expected_hash = hashlib.sha256(original).digest()
        sessions = {}
        for uid in (alice, bob):
            headers = {"Authorization": f"Bearer {uid}"}
            downloaded = client.get(f"/rooms/{code}/material", headers=headers)
            assert downloaded.status_code == 200, downloaded.text
            assert hashlib.sha256(downloaded.content).digest() == expected_hash
            sid = str(uuid.uuid4())
            sessions[uid] = sid
            response = client.post(
                f"/rooms/{code}/sessions",
                headers=headers,
                json={"sessionId": sid, "localMaterialId": f"local-{uid}", "materialName": "notes.txt"},
            )
            assert response.status_code == 200, response.text
        clock.now += 1_500_000
        for uid, sid in sessions.items():
            headers = {"Authorization": f"Bearer {uid}"}
            assert client.post(f"/sessions/{sid}/pause", headers=headers).status_code == 200
            payload = {
                "sessionId": sid,
                "checkpointId": "checkpoint-1",
                "materialId": material,
                "fromPage": 1,
                "toPage": 1,
                "summary": "The material explains how cells use nutrients and energy to support growth through a range of chemical reactions.",
            }
            grade = client.post("/checkpoint/score", headers=headers, json=payload)
            assert grade.status_code == 200, grade.text
            assert client.post("/checkpoint/score", headers=headers, json=payload).json() == grade.json()
            finish = client.post(f"/sessions/{sid}/finish", headers=headers, json={"abandoned": False})
            assert finish.status_code == 200, finish.text
            assert finish.json()["roomCode"] == code
            assert finish.json()["dawgScore"] == 94
            assert (
                client.post(f"/sessions/{sid}/finish", headers=headers, json={"abandoned": False}).json()
                == finish.json()
            )
        # Concurrent real SDK transactions must not award battles twice.
        with ThreadPoolExecutor(max_workers=4) as pool:
            results = list(pool.map(lambda _: app.state.service.settle_room(code, alice), range(4)))
        assert all(result["status"] == "finished" for result in results)
        for uid in (alice, bob):
            profile = db.document(f"users/{uid}").get().to_dict()
            assert profile["battlesPlayed"] == profile["sessionsPlayed"] == 1
            assert profile["xp"] > 0 and profile["rp"] == 0
        assert client.get("/sessions/active").json() == {"session": None}
        store.ready()
        # Firebase's Storage emulator implements object APIs, not the bucket
        # metadata endpoint used by production readiness. Do not fake that probe.
        try:
            blobs.ready()
        except NotFound as exc:
            assert "/storage/v1/b/" in str(exc)
            assert client.get("/ready").status_code == 503
        else:
            assert client.get("/ready").status_code == 200
    db.close()
    storage_client.close()
    print(
        "EMULATOR_SMOKE_OK real=Firestore+Storage identical-material=true replay-safe=true concurrent-settlement=true"
    )


if __name__ == "__main__":
    run()
