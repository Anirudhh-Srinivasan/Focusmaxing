"""Fail-closed deployment configuration. No implicit development fallbacks."""

import os
from dataclasses import dataclass


@dataclass(frozen=True)
class Settings:
    environment: str = "production"
    dev_auth: bool = False
    store_backend: str = "firebase"
    project_id: str = ""
    storage_bucket: str = ""
    groq_api_key: str = ""
    groq_model: str = "llama-3.3-70b-versatile"
    service_account_json: str = ""
    host: str = "127.0.0.1"

    @classmethod
    def from_env(cls):
        if os.getenv("DEV_AUTH", "0") not in {"0", "1"}:
            raise ValueError("DEV_AUTH must be 0 or 1")
        return cls(
            environment=os.getenv("APP_ENV", "production"),
            dev_auth=os.getenv("DEV_AUTH", "0") == "1",
            store_backend=os.getenv("STORE_BACKEND", "firebase"),
            project_id=os.getenv("FIREBASE_PROJECT_ID", "").strip(),
            storage_bucket=os.getenv("FIREBASE_STORAGE_BUCKET", "").strip(),
            groq_api_key=os.getenv("GROQ_API_KEY", "").strip(),
            groq_model=os.getenv("GROQ_MODEL", "llama-3.3-70b-versatile").strip(),
            service_account_json=os.getenv("FIREBASE_SERVICE_ACCOUNT_JSON", "").strip(),
            host=os.getenv("HOST", "127.0.0.1"),
        )

    def validate(self, *, injected=False):
        if self.environment not in {"production", "development", "test"}:
            raise ValueError("APP_ENV must be production, development or test")
        if self.store_backend not in {"firebase", "memory"}:
            raise ValueError("STORE_BACKEND must be firebase or memory")
        local = self.environment in {"development", "test"}
        if (self.dev_auth or self.store_backend == "memory" or injected) and not local:
            raise ValueError("Development auth/stores are prohibited in production")
        if self.dev_auth and self.host not in {"127.0.0.1", "localhost", "::1"}:
            raise ValueError("Development authentication requires a loopback HOST")
        if self.environment == "production" and any(
            os.getenv(key)
            for key in ("FIREBASE_AUTH_EMULATOR_HOST", "FIRESTORE_EMULATOR_HOST", "STORAGE_EMULATOR_HOST")
        ):
            raise ValueError("Firebase emulators are prohibited in production")
        if (
            self.store_backend == "firebase"
            and not injected
            and (not self.project_id or not self.storage_bucket or not self.groq_api_key)
        ):
            raise ValueError("Firebase project, storage bucket and Groq key are required")
        if not self.groq_model:
            raise ValueError("GROQ_MODEL must not be empty")

    @property
    def fast_sessions(self):
        return self.environment in {"development", "test"}
