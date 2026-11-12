"""Isolated parser executable: bounded address space, CPU, input and output.

Deliberately self-contained so `python -I` never imports the application/secrets.
"""

import json
import re
import resource
import sys
from io import BytesIO

MAX_CHARS = 2_000_000
MAX_PAGES = 300


def split_txt_pages(text, words_per_page=300):
    words = text.split()
    if not words:
        raise ValueError("The text file is empty.")
    if len(words) > MAX_PAGES * words_per_page:
        raise ValueError("Materials may contain at most 300 pages.")
    return [" ".join(words[index : index + words_per_page]) for index in range(0, len(words), words_per_page)]


def parse(data, suffix):
    if suffix == "txt":
        try:
            text = data.decode("utf-8-sig")
        except UnicodeDecodeError as exc:
            raise ValueError("Text files must use UTF-8 encoding.") from exc
        if "\x00" in text:
            raise ValueError("Choose a UTF-8 text file without binary data.")
        if len(text) > MAX_CHARS:
            raise ValueError("Material text is too large.")
        return split_txt_pages(text)
    from pypdf import PdfReader

    if not data.startswith(b"%PDF-"):
        raise ValueError("This PDF could not be read. Try a text-based PDF.")
    reader = PdfReader(BytesIO(data), strict=True)
    if reader.is_encrypted:
        raise ValueError("Password-protected PDFs are not supported.")
    if len(reader.pages) > MAX_PAGES:
        raise ValueError("PDFs may contain at most 300 pages.")
    pages = []
    total = 0
    for page in reader.pages:
        text = (page.extract_text() or "").strip()
        total += len(text)
        if total > MAX_CHARS:
            raise ValueError("Extracted material text is too large.")
        pages.append(text)
    if not pages or not any(re.search(r"\w", page) for page in pages):
        raise ValueError("This PDF has no extractable text. Scanned PDFs are not supported.")
    return pages


def main():
    resource.setrlimit(resource.RLIMIT_AS, (512 * 1024 * 1024,) * 2)
    resource.setrlimit(resource.RLIMIT_CPU, (10, 10))
    resource.setrlimit(resource.RLIMIT_NOFILE, (32, 32))
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
    try:
        data = sys.stdin.buffer.read(20 * 1024 * 1024 + 1)
        if len(data) > 20 * 1024 * 1024:
            raise ValueError("File exceeds the upload limit.")
        result = {"pages": parse(data, sys.argv[1])}
    except ValueError as exc:
        result = {"error": str(exc)[:300]}
    except Exception:
        result = {"error": "This PDF could not be read within resource limits. Try a text-based PDF."}
    sys.stdout.write(json.dumps(result))


if __name__ == "__main__":
    main()
