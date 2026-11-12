import re

from fastapi import HTTPException


def authenticate(headers, settings, verifier):
    if settings.dev_auth:
        uid = headers.get("x-dev-user", "")
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,128}", uid):
            raise HTTPException(401, "An explicit valid X-Dev-User is required.")
        return uid
    authorization = headers.get("authorization", "")
    parts = authorization.split()
    if len(parts) != 2 or parts[0].lower() != "bearer" or len(parts[1]) > 8192:
        raise HTTPException(
            401, "A Firebase Bearer ID token is required.", headers={"WWW-Authenticate": "Bearer"}
        )
    try:
        decoded = verifier(parts[1])
        uid = decoded["uid"]
        if not isinstance(uid, str) or not 1 <= len(uid) <= 128 or "/" in uid or uid in {".", ".."}:
            raise ValueError("Invalid user id")
        return uid
    except HTTPException:
        raise
    except Exception as exc:
        from firebase_admin import auth

        if isinstance(exc, (auth.CertificateFetchError, auth.UnexpectedResponseError)):
            raise HTTPException(503, "Token verification is temporarily unavailable.") from exc
        raise HTTPException(
            401,
            "The Firebase ID token is invalid, expired, revoked or disabled.",
            headers={"WWW-Authenticate": "Bearer"},
        ) from exc
