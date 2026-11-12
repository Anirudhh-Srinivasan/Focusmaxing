"""Credential-free launcher smoke; explicitly volatile local development stores.

This tests the actual TCP/uvicorn/parser path, not Firebase or a live provider.
Run from backend: .venv/bin/python tests/smoke_http.py
"""

import json
import os
import signal
import socket
import subprocess
import sys
import time
import uuid
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen


def main():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    env = {
        **os.environ,
        "APP_ENV": "development",
        "STORE_BACKEND": "memory",
        "DEV_AUTH": "1",
        "HOST": "127.0.0.1",
        "PORT": str(port),
        "WEB_CONCURRENCY": "1",
        "GROQ_API_KEY": "",
        "PYTHONDONTWRITEBYTECODE": "1",
    }
    process = subprocess.Popen(
        [sys.executable, "server.py"],
        cwd=Path(__file__).resolve().parents[1],
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        start_new_session=True,
    )
    base_url = f"http://127.0.0.1:{port}"

    def request(path, data=None, content_type=None, authenticated=True):
        headers = {"X-Dev-User": "smoke-user"} if authenticated else {}
        if content_type:
            headers["Content-Type"] = content_type
        try:
            response = urlopen(Request(base_url + path, data=data, headers=headers), timeout=5)
        except HTTPError as error:
            response = error
        with response:
            return response.status, json.loads(response.read())

    try:
        for _ in range(100):
            if process.poll() is not None:
                raise RuntimeError("Local smoke server exited before becoming healthy")
            try:
                if request("/health")[0] == 200:
                    break
            except URLError:
                time.sleep(0.05)
        else:
            raise RuntimeError("Local smoke server did not become healthy")
        assert request("/ready")[0] == 503  # No Groq credentials; never manufacture readiness.
        assert request("/checkpoint/score", b"{}", "application/json", authenticated=False)[0] == 401
        boundary = "focus-smoke-boundary"
        multipart = (
            f'--{boundary}\r\nContent-Disposition: form-data; name="topic"\r\n\r\nBiology\r\n'
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="notes.txt"\r\n'
            f"Content-Type: text/plain\r\n\r\nStudy notes on cells\r\n--{boundary}--\r\n"
        ).encode()
        status, uploaded = request("/materials", multipart, f"multipart/form-data; boundary={boundary}")
        assert status == 200 and uploaded["pageWordCounts"] == [4]
        checkpoint = {
            "materialId": uploaded["materialId"],
            "fromPage": 1,
            "toPage": 1,
            "nothingCovered": True,
        }
        assert request("/checkpoint/score", json.dumps(checkpoint).encode(), "application/json")[0] == 200
        start = {
            "sessionId": str(uuid.uuid4()),
            "materialId": uploaded["materialId"],
            "materialName": "notes.txt",
            "topic": "Biology",
            "localMaterialId": "local",
            "durationSeconds": 1500,
            "startPage": 1,
        }
        status, error = request("/sessions/start", json.dumps(start).encode(), "application/json")
        assert status == 409 and error["detail"]["code"] == "profile_required"
        print(
            "HTTP_SMOKE_OK health=200 readiness=503 unauthenticated=401 upload=200 no-content=200 profile-required=409"
        )
    finally:
        os.killpg(process.pid, signal.SIGTERM)
        process.communicate(timeout=10)


if __name__ == "__main__":
    main()
