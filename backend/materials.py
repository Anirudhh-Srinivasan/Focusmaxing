import json
import subprocess
import sys
import threading
from pathlib import Path

from fastapi import HTTPException

from constants import MAX_CONTEXT_WORDS, MAX_UPLOAD_BYTES, SAMPLED_EXCERPT_COUNT
from models import WORD_RE

_parsers = threading.BoundedSemaphore(2)


def extract_material(filename, content_type, data):
    suffix = filename.rsplit(".", 1)[-1].lower() if "." in filename else ""
    allowed = {"pdf": "application/pdf", "txt": "text/plain"}
    if suffix not in allowed or content_type not in {None, "", "application/octet-stream", allowed[suffix]}:
        raise ValueError("Choose one PDF or plain-text (.txt) file with a matching media type.")
    if len(data) > MAX_UPLOAD_BYTES:
        raise HTTPException(413, "File exceeds the 20 MiB upload limit.")
    if not _parsers.acquire(blocking=False):
        raise HTTPException(503, "Material parser is busy. Retry shortly.", headers={"Retry-After": "5"})
    try:
        try:
            process = subprocess.run(
                [sys.executable, "-I", str(Path(__file__).with_name("parse_worker.py")), suffix],
                input=data,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                timeout=15,
                check=True,
                # Never expose credentials to the untrusted-document parser.
                env={"PATH": "/usr/bin:/bin", "LANG": "C.UTF-8"},
            )
            result = json.loads(process.stdout)
        except (subprocess.SubprocessError, ValueError) as exc:
            raise ValueError("Material could not be parsed within resource limits.") from exc
        if "error" in result:
            raise ValueError(result["error"])
        return result["pages"]
    finally:
        _parsers.release()


def sample_range_text(pages, max_words=MAX_CONTEXT_WORDS):
    source = "\n\n".join(pages)
    tokens = list(WORD_RE.finditer(source))
    if len(tokens) <= max_words:
        return source
    count = min(SAMPLED_EXCERPT_COUNT, max_words)
    words = max(1, max_words // count)
    last = max(0, len(tokens) - words)
    starts = [last // 2] if count == 1 else [round(i * last / (count - 1)) for i in range(count)]
    return "\n\n[… ]\n\n".join(source[tokens[s].start() : tokens[s + words - 1].end()] for s in starts)
