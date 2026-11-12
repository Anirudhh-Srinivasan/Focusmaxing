"""Serializable document transactions and private, durable material blobs.

All transaction writes are buffered until *after* every read, including room
queries. Callbacks must be side-effect free: Firestore can retry them.
"""

import copy
import json
import logging
import threading
from typing import Protocol

from google.api_core.retry import Retry

RPC_TIMEOUT = 10
RPC_RETRY = Retry(initial=0.2, maximum=1, deadline=12)


class UnitOfWork(Protocol):
    def get(self, path: str) -> dict | None: ...
    def collection(self, path: str, limit: int) -> list[tuple[str, dict]]: ...
    def put(self, path: str, value: dict): ...


class DocumentStore(Protocol):
    def run(self, callback): ...
    def ready(self): ...


class BufferedTransaction:
    def __init__(self, db, transaction):
        self.db, self.transaction = db, transaction
        self.writes = {}
        self.cache = {}

    def get(self, path):
        if path in self.writes:
            return copy.deepcopy(self.writes[path])
        if path not in self.cache:
            snapshot = self.db.document(path).get(
                transaction=self.transaction, timeout=RPC_TIMEOUT, retry=RPC_RETRY
            )
            self.cache[path] = snapshot.to_dict() if snapshot.exists else None
        return copy.deepcopy(self.cache[path])

    def collection(self, path, limit):
        return [
            (snapshot.id, snapshot.to_dict())
            for snapshot in self.db.collection(path)
            .limit(limit)
            .stream(transaction=self.transaction, timeout=RPC_TIMEOUT, retry=RPC_RETRY)
        ]

    def put(self, path, value):
        self.writes[path] = copy.deepcopy(value)

    def flush(self):
        for path, value in self.writes.items():
            self.transaction.set(self.db.document(path), value)


class FirestoreStore:
    def __init__(self, db):
        self.db = db

    def run(self, callback):
        from google.cloud import firestore

        @firestore.transactional
        def execute(transaction):
            unit = BufferedTransaction(self.db, transaction)
            result = callback(unit)
            unit.flush()
            return result

        return execute(self.db.transaction(max_attempts=5))

    def ready(self):
        self.db.document("backendHealth/probe").get(timeout=5, retry=None)


class FirebaseBlobs:
    """Original + parsed material reside in Firebase Storage, never process RAM only."""

    def __init__(self, bucket):
        self.bucket = bucket

    def put(self, material_id, original, pages, content_type):
        root = f"backend/materials/{material_id}"
        original_blob = self.bucket.blob(f"{root}/original")
        parsed_blob = self.bucket.blob(f"{root}/parsed.json")
        try:
            original_blob.upload_from_string(
                original,
                content_type=content_type,
                if_generation_match=0,
                timeout=RPC_TIMEOUT,
                retry=RPC_RETRY,
            )
            parsed_blob.upload_from_string(
                json.dumps(pages).encode(),
                content_type="application/json",
                if_generation_match=0,
                timeout=RPC_TIMEOUT,
                retry=RPC_RETRY,
            )
        except Exception:
            # No public metadata is published until both objects are durable.
            self.delete(material_id)
            raise

    def pages(self, material_id):
        return json.loads(
            self.bucket.blob(f"backend/materials/{material_id}/parsed.json").download_as_bytes(
                timeout=RPC_TIMEOUT, retry=RPC_RETRY
            )
        )

    def original(self, material_id):
        return self.bucket.blob(f"backend/materials/{material_id}/original").download_as_bytes(
            timeout=RPC_TIMEOUT, retry=RPC_RETRY
        )

    def delete(self, material_id):
        for name in ("original", "parsed.json"):
            try:
                self.bucket.blob(f"backend/materials/{material_id}/{name}").delete(timeout=5, retry=None)
            except Exception as exc:
                logging.getLogger("focusmaxxing").warning(
                    json.dumps(
                        {
                            "event": "blob_cleanup_failed",
                            "errorType": type(exc).__name__,
                        }
                    )
                )

    def ready(self):
        self.bucket.reload(timeout=5, retry=None)


class MemoryTransaction:
    def __init__(self, docs):
        self.docs = docs

    def get(self, path):
        return copy.deepcopy(self.docs.get(path))

    def put(self, path, value):
        self.docs[path] = copy.deepcopy(value)

    def collection(self, path, limit):
        prefix = path + "/"
        return sorted(
            [
                (key[len(prefix) :], copy.deepcopy(value))
                for key, value in self.docs.items()
                if key.startswith(prefix) and "/" not in key[len(prefix) :]
            ]
        )[:limit]


class MemoryStore:
    """Explicit test/development injection only. Never a Firebase failure fallback."""

    def __init__(self):
        self.docs = {}
        self.lock = threading.RLock()

    def run(self, callback):
        with self.lock:
            working = copy.deepcopy(self.docs)
            result = callback(MemoryTransaction(working))
            self.docs = working
            return copy.deepcopy(result)

    def ready(self):
        pass


class MemoryBlobs:
    def __init__(self):
        self.objects = {}

    def put(self, material_id, original, pages, content_type):
        self.objects[material_id] = (original, copy.deepcopy(pages))

    def pages(self, material_id):
        return copy.deepcopy(self.objects[material_id][1])

    def original(self, material_id):
        return self.objects[material_id][0]

    def delete(self, material_id):
        self.objects.pop(material_id, None)

    def ready(self):
        pass
