import asyncio
import json
from dataclasses import replace
from io import BytesIO
from unittest.mock import Mock

import pytest
from fastapi import HTTPException
from fastapi.testclient import TestClient
from firebase_admin import auth
from pypdf import PdfWriter

import main
from authentication import authenticate
from config import Settings
from constants import MAX_UPLOAD_BYTES, RATE_LIMIT_REQUESTS
from main import RateLimiter, create_app
from materials import extract_material, sample_range_text
from models import count_words
from parse_worker import split_txt_pages
from persistence import MemoryBlobs, MemoryStore


def test_txt_virtual_pages_and_range_sampling():
    pages = split_txt_pages(" ".join(f"word{i}" for i in range(307)))
    assert [count_words(page) for page in pages] == [300, 7]
    text = " ".join(f"word{i}" for i in range(36_000))
    sampled = sample_range_text([text])
    assert "word0" in sampled and "word35999" in sampled
    assert "word18000" in sampled and count_words(sampled) <= 12_000
    assert sample_range_text(["first", "second"]) == "first\n\nsecond"


def test_upload_persists_original_and_parsed_text(client, harness):
    response = client.post(
        "/materials", data={"topic": "Math"}, files={"file": ("notes.txt", b"one two three", "text/plain")}
    )
    assert response.status_code == 200, response.text
    assert response.json()["pageWordCounts"] == [3]
    mid = response.json()["materialId"]
    assert harness.blobs.original(mid) == b"one two three"
    assert harness.blobs.pages(mid) == ["one two three"]
    assert harness.read(f"backendMaterials/{mid}")["ownerUid"] == "alice"


@pytest.mark.parametrize(
    "filename,content_type,data",
    [
        ("bad.exe", "text/plain", b"plain"),
        ("bad.txt", "application/pdf", b"text"),
        ("bad.txt", "text/plain", b"\xff"),
        ("empty.txt", "text/plain", b""),
        ("binary.txt", "text/plain", b"binary\x00data"),
        ("bad.pdf", "application/pdf", b"garbage"),
        ("huge.txt", "text/plain", b"word " * 90_001),
        ("large.txt", "text/plain", b"x" * 2_000_001),
    ],
)
def test_invalid_files_rejected(client, filename, content_type, data):
    response = client.post(
        "/materials", data={"topic": "Math"}, files={"file": (filename, data, content_type)}
    )
    assert response.status_code == 422, response.text


@pytest.mark.parametrize("kind", ["scanned", "encrypted", "too_many_pages"])
def test_pdf_constraints(client, kind):
    writer, output = PdfWriter(), BytesIO()
    for _ in range(301 if kind == "too_many_pages" else 1):
        writer.add_blank_page(width=100, height=100)
    if kind == "encrypted":
        writer.encrypt("secret")
    writer.write(output)
    response = client.post(
        "/materials",
        data={"topic": "Math"},
        files={"file": ("notes.pdf", output.getvalue(), "application/pdf")},
    )
    assert response.status_code == 422
    expected = {
        "scanned": "no extractable text",
        "encrypted": "Password-protected",
        "too_many_pages": "300 pages",
    }
    assert expected[kind] in response.text


def test_valid_pdf_extraction(client):
    from pypdf.generic import DecodedStreamObject, DictionaryObject, NameObject

    writer, output = PdfWriter(), BytesIO()
    page = writer.add_blank_page(width=100, height=100)
    font = DictionaryObject(
        {
            NameObject("/Type"): NameObject("/Font"),
            NameObject("/Subtype"): NameObject("/Type1"),
            NameObject("/BaseFont"): NameObject("/Helvetica"),
        }
    )
    page[NameObject("/Resources")] = DictionaryObject(
        {NameObject("/Font"): DictionaryObject({NameObject("/F1"): writer._add_object(font)})}
    )
    stream = DecodedStreamObject()
    stream.set_data(b"BT /F1 12 Tf 10 10 Td (hello study world) Tj ET")
    page[NameObject("/Contents")] = writer._add_object(stream)
    writer.write(output)
    response = client.post(
        "/materials",
        data={"topic": "Math"},
        files={"file": ("notes.pdf", output.getvalue(), "application/pdf")},
    )
    assert response.status_code == 200, response.text
    assert response.json()["pageWordCounts"] == [3]


def test_parser_timeout_and_overload(monkeypatch):
    import subprocess

    import materials

    monkeypatch.setattr(
        materials.subprocess, "run", Mock(side_effect=subprocess.TimeoutExpired("parser", 15))
    )
    with pytest.raises(ValueError, match="resource limits"):
        extract_material("notes.pdf", "application/pdf", b"%PDF-1.7")
    assert materials._parsers.acquire(False)
    assert materials._parsers.acquire(False)
    try:
        with pytest.raises(HTTPException) as error:
            extract_material("notes.txt", "text/plain", b"text")
        assert error.value.status_code == 503
    finally:
        materials._parsers.release()
        materials._parsers.release()


@pytest.mark.parametrize(
    "data,files",
    [
        ({"topic": " "}, {"file": ("x.txt", b"text", "text/plain")}),
        ({"topic": "x", "extra": "bad"}, {"file": ("x.txt", b"text", "text/plain")}),
        (
            {"topic": "x"},
            [("file", ("x.txt", b"text", "text/plain")), ("file", ("y.txt", b"text", "text/plain"))],
        ),
    ],
)
def test_multipart_shape_bounded(client, data, files):
    assert client.post("/materials", data=data, files=files).status_code in {400, 422}


def test_body_limit_content_length_and_chunked(client):
    response = client.post("/checkpoint/score", content=b"{}", headers={"Content-Length": "999999"})
    assert response.status_code == 413
    response = client.post("/checkpoint/score", content=iter([b"x" * 9000, b"y" * 9000]))
    assert response.status_code == 413
    assert (
        client.post(
            "/materials", content=b"x", headers={"Content-Length": str(MAX_UPLOAD_BYTES + 65537)}
        ).status_code
        == 413
    )
    assert client.post("/materials", content=b"x", headers={"Content-Length": "-1"}).status_code == 400


def test_file_size_limit(client, monkeypatch):
    monkeypatch.setattr(main, "MAX_UPLOAD_BYTES", 10)
    response = client.post(
        "/materials", data={"topic": "Math"}, files={"file": ("notes.txt", b"x" * 11, "text/plain")}
    )
    assert response.status_code == 413


def test_health_readiness_and_failure_sanitization(client, harness, caplog, monkeypatch):
    assert client.get("/health", headers={"X-Dev-User": ""}).json() == {"status": "ok"}
    assert client.get("/ready").status_code == 200
    monkeypatch.setattr(harness.blobs, "ready", Mock(side_effect=RuntimeError("SECRET")))
    response = client.get("/ready")
    assert response.status_code == 503 and "SECRET" not in response.text
    monkeypatch.setattr(harness.blobs, "put", Mock(side_effect=RuntimeError("SECRET")))
    response = client.post(
        "/materials", data={"topic": "Math"}, files={"file": ("notes.txt", b"PRIVATE TEXT", "text/plain")}
    )
    assert response.status_code == 503
    assert "SECRET" not in caplog.text and "PRIVATE TEXT" not in caplog.text
    assert response.headers["x-request-id"]
    assert response.headers["cache-control"] == "no-store"
    log = [json.loads(record.message) for record in caplog.records if record.name == "focusmaxxing"]
    assert any(event["event"] == "request_failure" for event in log)


@pytest.mark.parametrize(
    "authorization", ["", "token-only", "Basic token", "Bearer", "Bearer a b", "Bearer " + "x" * 8193]
)
def test_auth_requires_bearer_scheme(authorization):
    verifier = Mock()
    with pytest.raises(HTTPException) as error:
        authenticate({"authorization": authorization}, Settings(), verifier)
    assert error.value.status_code == 401
    verifier.assert_not_called()


@pytest.mark.parametrize(
    "exception",
    [
        ValueError("bad"),
        auth.RevokedIdTokenError("revoked"),
        auth.UserDisabledError("disabled"),
        auth.ExpiredIdTokenError("expired", cause=None),
    ],
)
def test_invalid_revoked_disabled_expired_token(exception):
    with pytest.raises(HTTPException) as error:
        authenticate(
            {"authorization": "Bearer token", "x-dev-user": "attacker"},
            Settings(),
            Mock(side_effect=exception),
        )
    assert error.value.status_code == 401


def test_auth_verification_outage_and_valid_token():
    with pytest.raises(HTTPException) as error:
        authenticate(
            {"authorization": "Bearer token"},
            Settings(),
            Mock(side_effect=auth.CertificateFetchError("offline", cause=None)),
        )
    assert error.value.status_code == 503
    assert (
        authenticate({"authorization": "bEaReR token"}, Settings(), lambda token: {"uid": "real-user"})
        == "real-user"
    )
    with pytest.raises(HTTPException):
        authenticate({"authorization": "Bearer token"}, Settings(), lambda token: {"uid": "bad/path"})


def test_dev_auth_explicit_and_scoped(client):
    client.headers.clear()
    assert client.post("/checkpoint/score", content=b"not-json").status_code == 401
    assert client.post("/checkpoint/score", headers={"X-Dev-User": "bad/path"}).status_code == 401


@pytest.mark.parametrize(
    "settings",
    [
        Settings(dev_auth=True),
        Settings(store_backend="memory"),
        Settings(environment="development", dev_auth=True, host="0.0.0.0"),
        Settings(environment="typo"),
        Settings(store_backend="typo"),
        Settings(),
    ],
)
def test_configuration_fail_closed(settings):
    with pytest.raises(ValueError):
        settings.validate()


def test_production_injection_and_emulator_guard(monkeypatch):
    with pytest.raises(ValueError):
        Settings(project_id="project", storage_bucket="bucket", groq_api_key="key").validate(injected=True)
    monkeypatch.setenv("FIRESTORE_EMULATOR_HOST", "localhost:8080")
    with pytest.raises(ValueError, match="emulators"):
        Settings(project_id="project", storage_bucket="bucket", groq_api_key="key").validate()
    monkeypatch.setenv("DEV_AUTH", "true")
    with pytest.raises(ValueError):
        Settings.from_env()


def test_production_auth_calls_admin_revocation_check(harness, monkeypatch):
    verifier = Mock(return_value={"uid": "alice"})
    monkeypatch.setattr(main.auth, "verify_id_token", verifier)
    settings = replace(harness.settings, dev_auth=False)
    app = create_app(settings, store=harness.store, blobs=harness.blobs, grader=harness.grader)
    with TestClient(app) as client:
        assert (
            client.post(
                "/checkpoint/score",
                json=harness.checkpoint_payload().model_dump(),
                headers={"Authorization": "Bearer actual-token"},
            ).status_code
            == 200
        )
    verifier.assert_called_once_with("actual-token", app=None, check_revoked=True)


def test_rate_limit_distributed_between_instances(harness):
    left, right = RateLimiter(harness.store, harness.clock), RateLimiter(harness.store, harness.clock)
    for index in range(RATE_LIMIT_REQUESTS):
        (left if index % 2 else right).check("alice")
    with pytest.raises(HTTPException) as error:
        left.check("alice")
    assert error.value.status_code == 429
    right.check("bob")
    harness.clock.advance(60)
    right.check("alice")


def test_no_fake_persistence_when_firebase_fails(monkeypatch):
    settings = Settings(project_id="project", storage_bucket="bucket", groq_api_key="key")
    monkeypatch.setattr(
        main.firebase_admin, "initialize_app", Mock(side_effect=RuntimeError("no credentials"))
    )
    with pytest.raises(RuntimeError, match="no credentials"), TestClient(create_app(settings)):
        pass


def test_request_body_timeout(harness, monkeypatch):
    app = create_app(harness.settings, store=harness.store, blobs=harness.blobs, grader=harness.grader)
    with TestClient(app):
        middleware = main.BoundaryMiddleware(lambda *_: None, app)
        scope = {
            "type": "http",
            "method": "POST",
            "path": "/checkpoint/score",
            "headers": [(b"x-dev-user", b"alice")],
            "query_string": b"",
            "scheme": "http",
            "server": ("test", 80),
            "client": ("127.0.0.1", 12345),
        }
        sent = []

        async def receive():
            raise TimeoutError()

        async def send(message):
            sent.append(message)

        asyncio.run(middleware(scope, receive, send))
        assert sent[0]["status"] == 408


def test_validation_never_echoes_private_inputs(client):
    response = client.post("/checkpoint/score", json={"summary": "PRIVATE SUMMARY"})
    assert response.status_code == 422 and "PRIVATE SUMMARY" not in response.text
    assert client.post("/sessions/not-a-uuid/pause").status_code == 422
    assert client.post("/rooms/abc/start", json={}).status_code == 422


def test_empty_injected_store_requires_profile():
    settings = Settings(environment="test", dev_auth=True, store_backend="memory")
    with TestClient(create_app(settings, store=MemoryStore(), blobs=MemoryBlobs())) as client:
        assert client.get("/ready").status_code == 503  # no synthetic grader


def test_development_auth_denies_remote_peer(harness):
    app = create_app(harness.settings, store=harness.store, blobs=harness.blobs, grader=harness.grader)
    with TestClient(app, client=("203.0.113.10", 12345), headers={"X-Dev-User": "alice"}) as client:
        assert (
            client.post("/checkpoint/score", json=harness.checkpoint_payload().model_dump()).status_code
            == 403
        )
        assert client.get("/health").status_code == 200


def test_transition_bodies_rejected(client, harness):
    payload = harness.start_payload()
    assert client.post("/sessions/start", json=payload.model_dump()).status_code == 200
    assert (
        client.post(f"/sessions/{payload.sessionId}/pause", json={"activeSeconds": 10000}).status_code == 422
    )
    assert client.post(f"/sessions/{payload.sessionId}/resume", json={}).status_code == 422


def test_duplicate_auth_headers_and_extreme_content_length_rejected(client):
    assert (
        client.post(
            "/checkpoint/score",
            headers=[("Authorization", "Bearer first"), ("Authorization", "Bearer second")],
            content=b"{}",
        ).status_code
        == 401
    )
    assert (
        client.post("/checkpoint/score", headers={"Content-Length": "9" * 5000}, content=b"{}").status_code
        == 413
    )
