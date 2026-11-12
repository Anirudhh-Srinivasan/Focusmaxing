"""Container/local launcher with bounded HTTP concurrency and private request logging."""

import os
import sys


def main():
    port = int(os.getenv("PORT", "8000"))
    workers = int(os.getenv("WEB_CONCURRENCY", "1"))
    if not 1 <= port <= 65535 or not 1 <= workers <= 8:
        raise ValueError("PORT must be 1–65535; WEB_CONCURRENCY must be 1–8")
    host = os.getenv("HOST", "127.0.0.1")
    os.execv(
        sys.executable,
        [
            sys.executable,
            "-m",
            "uvicorn",
            "main:app",
            "--host",
            host,
            "--port",
            str(port),
            "--workers",
            str(workers),
            "--limit-concurrency",
            "64",
            "--timeout-keep-alive",
            "5",
            "--timeout-graceful-shutdown",
            "60",
            "--h11-max-incomplete-event-size",
            "16384",
            "--no-access-log",
            "--no-proxy-headers",
            "--log-level",
            "warning",
        ],
    )


if __name__ == "__main__":
    main()
