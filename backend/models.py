"""Public request models use the shared Kotlin camelCase contract."""

import re
from typing import Annotated
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, StringConstraints, field_validator, model_validator

Identifier = Annotated[str, StringConstraints(pattern=r"^[A-Za-z0-9_-]{1,128}$")]
Text = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=120)]


class RequestModel(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class MemberSessionRequest(RequestModel):
    sessionId: str
    localMaterialId: Identifier
    materialName: Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=255)]

    @field_validator("sessionId")
    @classmethod
    def valid_uuid(cls, value):
        if str(UUID(value)) != value.lower():
            raise ValueError("sessionId must be a canonical UUID")
        return value.lower()


class RoomStartRequest(RequestModel):
    materialId: Identifier
    topic: Text
    durationSeconds: int = Field(ge=120, le=5400)
    startPage: int = Field(ge=1, le=300)


class StartRequest(MemberSessionRequest, RoomStartRequest):
    pass


class FinishRequest(RequestModel):
    abandoned: bool


class ScoreRequest(RequestModel):
    materialId: Identifier
    fromPage: int = Field(ge=1, le=300)
    toPage: int = Field(ge=1, le=300)
    summary: str = Field(default="", max_length=5000)
    sessionId: str | None = None
    checkpointId: Identifier | None = None
    nothingCovered: bool = False

    @model_validator(mode="after")
    def validate_pair(self):
        if (self.sessionId is None) != (self.checkpointId is None):
            raise ValueError("sessionId and checkpointId must be supplied together")
        if self.sessionId is not None:
            self.sessionId = MemberSessionRequest.valid_uuid(self.sessionId)
        if self.toPage < self.fromPage or self.toPage - self.fromPage >= 60:
            raise ValueError("Select an ordered range of at most 60 pages")
        if not self.nothingCovered and not 15 <= count_words(self.summary) <= 150:
            raise ValueError("Recall must be between 15 and 150 words")
        return self


class GradeResponse(BaseModel):
    model_config = ConfigDict(extra="ignore", strict=True)
    recallScore: int = Field(ge=0, le=100)
    feedback: str = Field(min_length=1, max_length=600)
    keyPointsMissed: list[str] = Field(default_factory=list, max_length=5)
    pagesReflected: list[int] = Field(default_factory=list, max_length=300)

    @field_validator("feedback")
    @classmethod
    def feedback_sentences(cls, value):
        if not value.strip() or len(re.split(r"(?<=[.!?])\s+", value.strip())) > 2:
            raise ValueError("feedback must contain one or two sentences")
        return value.strip()

    @field_validator("keyPointsMissed")
    @classmethod
    def missed_points(cls, value):
        return [point.strip()[:300] for point in value if point.strip()]


WORD_RE = re.compile(r"\b[\w'-]+\b", re.UNICODE)


def count_words(text):
    return len(WORD_RE.findall(text))
