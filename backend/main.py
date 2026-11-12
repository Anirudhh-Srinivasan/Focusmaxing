from __future__ import annotations

import asyncio
import ipaddress
import json
import logging
import re
import threading
import time
import uuid
from contextlib import asynccontextmanager

import firebase_admin
from fastapi import Depends, FastAPI, HTTPException, Request, Response
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from firebase_admin import auth, credentials, firestore, storage
from google.api_core.exceptions import GoogleAPICallError
from starlette.concurrency import run_in_threadpool
from starlette.datastructures import UploadFile

from authentication import authenticate
from config import Settings
from constants import MAX_UPLOAD_BYTES, RATE_LIMIT_REQUESTS, RATE_LIMIT_WINDOW_SECONDS
from grading import GroqGrader
from materials import extract_material
from models import (
    FinishRequest,
    MemberSessionRequest,
    RoomStartRequest,
    ScoreRequest,
    StartRequest,
    count_words,
)
from persistence import FirebaseBlobs, FirestoreStore, MemoryBlobs, MemoryStore
from service import StudyService

logger = logging.getLogger("focusmaxxing")
logger.setLevel(logging.INFO)
if not logger.handlers:
    logger.addHandler(logging.StreamHandler())


class RateLimiter:
    """Distributed, per-UID fixed window; bounds cardinality without local unbounded buckets."""

    def __init__(self, store, clock):
        self.store, self.clock = store, clock

    def check(self, uid):
        now = self.clock()
        window = now // (RATE_LIMIT_WINDOW_SECONDS * 1000)

        def execute(tx):
            path = f"backendRateLimits/{uid}"
            state = tx.get(path) or {}
            count = state.get("count", 0) if state.get("window") == window else 0
            if count >= RATE_LIMIT_REQUESTS:
                raise HTTPException(
                    429, "Rate limit reached. Retry after a minute.", headers={"Retry-After": "60"}
                )
            tx.put(path, {"window": window, "count": count + 1})

        self.store.run(execute)


class BoundaryMiddleware:
    """Authenticate and bound raw streamed bodies *before* JSON/multipart parsing."""

    def __init__(self, app, owner):
        self.app, self.owner = app, owner
        self.upload_slots = threading.BoundedSemaphore(4)

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            return await self.app(scope, receive, send)
        request_id = str(uuid.uuid4())
        started = time.monotonic()
        status = 500
        slot = False
        request = Request(scope)

        async def send_logged(message):
            nonlocal status
            if message["type"] == "http.response.start":
                status = message["status"]
                message["headers"].extend(
                    [
                        (b"x-request-id", request_id.encode()),
                        (b"x-content-type-options", b"nosniff"),
                        (b"cache-control", b"no-store"),
                    ]
                )
            await send(message)

        try:
            if request.url.path not in {"/health", "/ready"}:
                if len(request.headers.getlist("authorization")) > 1:
                    raise HTTPException(401, "Supply exactly one Authorization header.")
                if self.owner.state.settings.dev_auth:
                    peer = request.client.host if request.client else ""
                    test_peer = self.owner.state.settings.environment == "test" and peer == "testclient"
                    try:
                        local_peer = ipaddress.ip_address(peer).is_loopback
                    except ValueError:
                        local_peer = False
                    if not (test_peer or local_peer):
                        raise HTTPException(403, "Development authentication is loopback-only.")
                uid = await run_in_threadpool(
                    authenticate, request.headers, self.owner.state.settings, self.owner.state.verifier
                )
                scope.setdefault("state", {})["uid"] = uid
                await run_in_threadpool(self.owner.state.limiter.check, uid)
            limit = MAX_UPLOAD_BYTES + 64 * 1024 if request.url.path == "/materials" else 16 * 1024
            length = request.headers.get("content-length")
            if length is not None:
                if not length.isdecimal():
                    raise HTTPException(400, "Invalid Content-Length.")
                if len(length) > 10 or int(length) > limit:
                    raise HTTPException(413, "Request body exceeds the size limit.")
            if request.url.path == "/materials":
                slot = self.upload_slots.acquire(blocking=False)
                if not slot:
                    raise HTTPException(503, "Upload capacity reached.", headers={"Retry-After": "5"})
            buffer = bytearray()
            deadline = time.monotonic() + 30
            while True:
                message = await asyncio.wait_for(receive(), timeout=max(0.001, deadline - time.monotonic()))
                if message["type"] == "http.disconnect":
                    return
                chunk = message.get("body", b"")
                if len(buffer) + len(chunk) > limit:
                    raise HTTPException(413, "Request body exceeds the size limit.")
                buffer.extend(chunk)
                if not message.get("more_body", False):
                    break
            body = bytes(buffer)
            if body and re.fullmatch(
                r"/sessions/[^/]+/(?:pause|resume)|/rooms/[^/]+/settle", request.url.path
            ):
                raise HTTPException(422, "This endpoint takes no request body.")
            delivered = False

            async def bounded_receive():
                nonlocal delivered
                if not delivered:
                    delivered = True
                    return {"type": "http.request", "body": body, "more_body": False}
                return await receive()

            await self.app(scope, bounded_receive, send_logged)
        except HTTPException as exc:
            await JSONResponse({"detail": exc.detail}, status_code=exc.status_code, headers=exc.headers)(
                scope, receive, send_logged
            )
        except TimeoutError:
            await JSONResponse({"detail": "Request body timed out."}, status_code=408)(
                scope, receive, send_logged
            )
        except Exception as exc:
            # Never log tokens, material text, summaries, credentials or exception messages.
            logger.error(
                json.dumps(
                    {"event": "request_failure", "requestId": request_id, "errorType": type(exc).__name__}
                )
            )
            await JSONResponse(
                {"detail": {"code": "service_unavailable", "message": "Service unavailable. Retry shortly."}},
                status_code=503,
            )(scope, receive, send_logged)
        finally:
            if slot:
                self.upload_slots.release()
            # Routes, not raw paths/UUIDs or query strings, keep logs private and bounded.
            route = scope.get("route")
            logger.info(
                json.dumps(
                    {
                        "event": "request",
                        "requestId": request_id,
                        "route": getattr(route, "path", "unmatched"),
                        "method": scope["method"],
                        "status": status,
                        "elapsedMs": round((time.monotonic() - started) * 1000),
                    }
                )
            )


def current_user(request: Request):
    return request.state.uid


def service(request: Request):
    return request.app.state.service


def valid_code(code):
    if not re.fullmatch(r"[A-Z0-9]{6}", code):
        raise HTTPException(422, "Room code must contain six uppercase letters or digits.")
    return code


def valid_session_id(session_id):
    try:
        return MemberSessionRequest.valid_uuid(session_id)
    except ValueError as exc:
        raise HTTPException(422, "Session ID must be a UUID.") from exc


def create_app(settings=None, *, store=None, blobs=None, grader=None, verifier=None, clock=None):
    injected = any(value is not None for value in (store, blobs, grader, verifier, clock))
    settings = settings or Settings.from_env()

    @asynccontextmanager
    async def lifespan(app):
        settings.validate(injected=injected)
        firebase_app = None
        actual_store, actual_blobs, actual_verifier = store, blobs, verifier
        if actual_store is None:
            if settings.store_backend == "memory":
                actual_store, actual_blobs = MemoryStore(), MemoryBlobs()
            else:
                credential = (
                    credentials.Certificate(json.loads(settings.service_account_json))
                    if settings.service_account_json
                    else None
                )
                firebase_app = firebase_admin.initialize_app(
                    credential,
                    {
                        "projectId": settings.project_id,
                        "storageBucket": settings.storage_bucket,
                        "httpTimeout": 10,
                    },
                    name=f"focusmaxxing-{uuid.uuid4()}",
                )
                actual_store = FirestoreStore(firestore.client(app=firebase_app))
                actual_blobs = FirebaseBlobs(storage.bucket(app=firebase_app))
        if actual_blobs is None:
            raise ValueError("An explicit blob store is required with an injected document store")
        if actual_verifier is None:

            def actual_verifier(token):
                return auth.verify_id_token(token, app=firebase_app, check_revoked=True)

        actual_grader = grader or GroqGrader(settings)
        app.state.settings, app.state.verifier = settings, actual_verifier
        app.state.service = StudyService(actual_store, actual_blobs, settings, actual_grader, clock)
        app.state.limiter = RateLimiter(actual_store, app.state.service.clock)
        try:
            yield
        finally:
            if isinstance(actual_grader, GroqGrader):
                actual_grader.close()
            if firebase_app:
                firebase_admin.delete_app(firebase_app)

    app = FastAPI(
        title="Focusmaxxing V1 beta", lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None
    )
    app.add_middleware(BoundaryMiddleware, owner=app)

    @app.exception_handler(RequestValidationError)
    async def invalid_request(request, exc):
        # Pydantic's default response echoes input values, including summaries.
        return JSONResponse(
            {"detail": {"code": "invalid_request", "message": "Invalid request fields or values."}},
            status_code=422,
        )

    @app.exception_handler(GoogleAPICallError)
    async def firebase_error(request, exc):
        return JSONResponse(
            {
                "detail": {
                    "code": "persistence_unavailable",
                    "message": "Persistence unavailable. Retry shortly.",
                }
            },
            status_code=503,
        )

    @app.get("/health")
    def health():
        return {"status": "ok"}

    @app.get("/ready")
    def ready(svc=Depends(service)):
        try:
            svc.store.ready()
            svc.blobs.ready()
            if isinstance(svc.grader, GroqGrader) and svc.grader.client is None:
                raise ValueError("Grader not configured")
        except Exception as exc:
            raise HTTPException(503, "Dependencies are not ready.") from exc
        return {"status": "ready"}

    @app.post("/materials")
    async def upload_material(request: Request, uid=Depends(current_user), svc=Depends(service)):
        async with request.form(max_files=1, max_fields=1, max_part_size=1024) as form:
            file, topic = form.get("file"), form.get("topic")
            if (
                set(form.keys()) != {"file", "topic"}
                or len(form.multi_items()) != 2
                or not isinstance(file, UploadFile)
                or not isinstance(topic, str)
                or not 1 <= len(topic.strip()) <= 120
            ):
                raise HTTPException(422, "Supply exactly one file and a topic of 1–120 characters.")
            data = await file.read(MAX_UPLOAD_BYTES + 1)
            if len(data) > MAX_UPLOAD_BYTES:
                raise HTTPException(413, "File exceeds the 20 MiB upload limit.")
            try:
                pages = await run_in_threadpool(
                    extract_material, file.filename or "", file.content_type, data
                )
            except ValueError as exc:
                raise HTTPException(422, str(exc)) from exc
            material_id = str(uuid.uuid4())
            content_type = (
                "application/pdf" if (file.filename or "").lower().endswith(".pdf") else "text/plain"
            )
            metadata = {
                "ownerUid": uid,
                "topic": topic.strip(),
                "pageCount": len(pages),
                "pageWordCounts": [count_words(page) for page in pages],
                "contentType": content_type,
                "createdAtMs": svc.clock(),
            }
            await run_in_threadpool(svc.blobs.put, material_id, data, pages, content_type)
            # Commit outcome may be ambiguous on network failure; retain blobs for reconciliation.
            await run_in_threadpool(
                svc.store.run, lambda tx: tx.put(f"backendMaterials/{material_id}", metadata)
            )
            return {
                "materialId": material_id,
                "pageCount": len(pages),
                "pageWordCounts": metadata["pageWordCounts"],
            }

    @app.post("/sessions/start")
    def start(payload: StartRequest, uid=Depends(current_user), svc=Depends(service)):
        return svc.start(payload, uid)

    @app.get("/sessions/active")
    def active_session(uid=Depends(current_user), svc=Depends(service)):
        return svc.active_session(uid)

    @app.post("/sessions/{session_id}/pause")
    def pause(session_id: str, uid=Depends(current_user), svc=Depends(service)):
        return svc.transition(valid_session_id(session_id), uid, True)

    @app.post("/sessions/{session_id}/resume")
    def resume(session_id: str, uid=Depends(current_user), svc=Depends(service)):
        return svc.transition(valid_session_id(session_id), uid, False)

    @app.post("/checkpoint/score")
    def checkpoint(payload: ScoreRequest, uid=Depends(current_user), svc=Depends(service)):
        return svc.checkpoint(payload, uid)

    @app.post("/sessions/{session_id}/finish")
    def finish(session_id: str, payload: FinishRequest, uid=Depends(current_user), svc=Depends(service)):
        return svc.finish(valid_session_id(session_id), uid, payload.abandoned)

    @app.post("/rooms/{code}/start")
    def room_start(code: str, payload: RoomStartRequest, uid=Depends(current_user), svc=Depends(service)):
        return svc.start_room(valid_code(code), payload, uid)

    @app.get("/rooms/{code}/material")
    def room_material(code: str, uid=Depends(current_user), svc=Depends(service)):
        content, content_type = svc.room_material(valid_code(code), uid)
        return Response(content, media_type=content_type, headers={"Content-Disposition": "attachment"})

    @app.post("/rooms/{code}/sessions")
    def room_session(
        code: str, payload: MemberSessionRequest, uid=Depends(current_user), svc=Depends(service)
    ):
        return svc.member_session(valid_code(code), payload, uid)

    @app.post("/rooms/{code}/settle")
    def room_settle(code: str, uid=Depends(current_user), svc=Depends(service)):
        return svc.settle_room(valid_code(code), uid)

    return app


# No .env is implicitly loaded. Local use: uvicorn --env-file .env main:app.
app = create_app()
