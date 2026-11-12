import json
from dataclasses import replace

import httpx
import pytest
from fastapi import HTTPException
from groq import Groq
from pydantic import ValidationError

from grading import GroqGrader, grade_with_retry
from models import GradeResponse


def completion(content):
    return {
        "id": "test",
        "object": "chat.completion",
        "created": 1,
        "model": "llama-3.3-70b-versatile",
        "choices": [
            {"index": 0, "finish_reason": "stop", "message": {"role": "assistant", "content": content}}
        ],
    }


def test_real_groq_sdk_serialization_with_mock_transport(harness):
    requests = []

    def handler(request):
        requests.append(request)
        return httpx.Response(200, json=completion(json.dumps(harness.grader.grade.model_dump())))

    client = Groq(
        api_key="test-not-a-real-key",
        max_retries=0,
        http_client=httpx.Client(transport=httpx.MockTransport(handler)),
    )
    grader = GroqGrader(replace(harness.settings, groq_api_key="test-not-a-real-key"), client)
    try:
        grade = grader(["selected material", "second page"], 4, "learner recall")
    finally:
        grader.close()
    assert grade.recallScore == 80
    assert len(requests) == 1 and requests[0].url.path == "/openai/v1/chat/completions"
    body = json.loads(requests[0].content)
    assert body["model"] == harness.settings.groq_model
    assert body["temperature"] == 0 and body["max_tokens"] == 700
    assert body["response_format"] == {"type": "json_object"}
    assert body["messages"][0]["role"] == "system" and "untrusted" in body["messages"][0]["content"]
    assert "PAGE 4:\nselected material" in body["messages"][1]["content"]
    assert "PAGE 5:\nsecond page" in body["messages"][1]["content"]
    assert requests[0].headers["authorization"] == "Bearer test-not-a-real-key"


def test_grade_schema_retry():
    results = iter(["not JSON", '{"recallScore":76,"feedback":"Good.","pagesReflected":[1]}'])
    assert grade_with_retry("context", "summary", lambda *_: next(results)).recallScore == 76
    with pytest.raises(HTTPException) as error:
        grade_with_retry("context", "summary", lambda *_: '{"recallScore":101,"feedback":"Bad."}')
    assert error.value.status_code == 502


@pytest.mark.parametrize(
    "changes",
    [
        {"recallScore": "80"},
        {"recallScore": True},
        {"recallScore": -1},
        {"feedback": "One. Two. Three."},
        {"feedback": " "},
        {"pagesReflected": ["1"]},
        {"keyPointsMissed": ["point"] * 6},
    ],
)
def test_invalid_grade_rejected(changes):
    with pytest.raises(ValidationError):
        GradeResponse(**{**dict(recallScore=80, feedback="Good."), **changes})


@pytest.mark.parametrize(
    "upstream,expected,calls", [(401, 502, 1), (429, 503, 2), (500, 502, 2), (408, 502, 2)]
)
def test_real_sdk_errors_bounded_and_sanitized(harness, monkeypatch, upstream, expected, calls):
    import grading

    monkeypatch.setattr(grading.time, "sleep", lambda *_: None)
    requests = []

    def handler(request):
        requests.append(request)
        return httpx.Response(upstream, json={"error": {"message": "PRIVATE PROVIDER ERROR", "type": "test"}})

    client = Groq(
        api_key="test", max_retries=0, http_client=httpx.Client(transport=httpx.MockTransport(handler))
    )
    grader = GroqGrader(harness.settings, client)
    try:
        with pytest.raises(HTTPException) as error:
            grader(["context"], 1, "summary")
        assert error.value.status_code == expected
        assert "PRIVATE" not in str(error.value.detail) and len(requests) == calls
    finally:
        grader.close()


def test_sdk_timeout_and_capacity(harness):
    requests = []

    def handler(request):
        requests.append(request)
        raise httpx.ReadTimeout("timeout", request=request)

    client = Groq(
        api_key="test", max_retries=0, http_client=httpx.Client(transport=httpx.MockTransport(handler))
    )
    grader = GroqGrader(harness.settings, client)
    try:
        with pytest.raises(HTTPException) as error:
            grader(["context"], 1, "summary")
        assert error.value.status_code == 504 and len(requests) == 2
        for _ in range(4):
            assert grader.slots.acquire(False)
        with pytest.raises(HTTPException) as error:
            grader(["context"], 1, "summary")
        assert error.value.status_code == 503
    finally:
        grader.close()
