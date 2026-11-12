# Backend V1 beta verification

Initial agent scope: backend/** only. Python 3.11.2, Linux/Debian; installed tooling
and dependencies in the ignored backend/.venv. Root contract/roadmap and Kotlin
scoring, accounting, models, repositories and AI service were read before edits.
No credentials were read from the ignored .env or embedded in source/tests.

## Actual command evidence

Final integration checks supersede the historical first-pass counts below:

- `.venv/bin/python -m pytest -q`: **134 passed**, no failures/skips.
- Ruff check/format, pip check and pip-audit: passed; no known Python advisories.
- Real Firestore/Storage emulator smoke passed upload, host start, identical-original
  hash checks, both member sessions/checkpoints/finish, replay and concurrent final
  settlement using actual Google SDK persistence. Only auth/AI are injected there.
- Storage emulator bucket-metadata readiness is unsupported (404), so `/ready`
  correctly returns 503 there. This is not live bucket/IAM validation.
- Added owner-only active-session discovery, persistent roomCode history, four
  maintenance dry-run/idempotency/expiry/failure tests and an owner-scoped recovery test.
- `maintenance.py --help` is a credential-free CLI check; live scheduled invocation
  still requires the owner's environment/identity and provisioned scheduler.

Commands below ran from backend/ except the final two Git checks, which ran from
the repository root.

| Command | Actual result |
|---|---|
| `python -m venv .venv` then `.venv/bin/python -m pip install -r requirements.txt` (baseline dependencies) | successful |
| `.venv/bin/python -m pytest -q` before source changes | **10 passed**, 1 dependency deprecation warning |
| `git show HEAD:backend/main.py \| .venv/bin/python -m ruff check --stdin-filename main.py -` under the new backend Ruff config | baseline main.py: **4 errors** (import order, legacy Callable import, import below dotenv call) |
| `.venv/bin/python -m pip install -r requirements-dev.txt` | successful; final versions resolve/install |
| `.venv/bin/python -m ruff format .` | successful; final edit pass: 2 reformatted, 20 unchanged |
| `.venv/bin/python -m pytest -q` final | **129 passed in 3.29s**, no warnings/skips/failures |
| `.venv/bin/python -m ruff check .` final | **All checks passed** |
| `.venv/bin/python -m ruff format --check .` final | **22 files already formatted** |
| `.venv/bin/python -m pip check` final | **No broken requirements found** |
| `.venv/bin/python -m pip_audit` final | **No known vulnerabilities found** |
| `.venv/bin/python tests/smoke_http.py` | **HTTP_SMOKE_OK health=200 readiness=503 unauthenticated=401 upload=200 no-content=200 profile-required=409** |
| `command -v docker \|\| true` | no output: Docker is unavailable; no image build/run claimed |
| `git diff --check -- backend` | clean, exit 0 |
| `git check-ignore backend/.venv/bin/python backend/.env` | both paths ignored |

Incremental pytest runs included 86 passing plus one test-fixture constructor
failure (fixed), then 115, 121, 127, 128 and finally 129 passing tests. A later
synthetic ASGI timeout test needed a loopback client address after the new dev
peer guard (fixed). Ruff caught one local test import ordering issue (fixed).
Dependency audit rejected a provisional Starlette 0.52.1 pin; final 1.10.0 plus
explicit httpx2 test dependency passes without the earlier deprecation warnings.
Venv pip/setuptools were upgraded to resolved 26.3/84.2.1; Docker uses those pins.

The TCP smoke launches the real server.py/uvicorn process with **explicit local
development memory stores**, no Groq key, and the real isolated parser. Readiness
503 and profile-required 409 are intentional: no synthetic grader/profile is
created. This is not a live Firebase or Groq smoke.

## Coverage represented by the 129 tests

- Legacy XP rounding, word/reflected-page credit, 400 WPM cap, recall cutoff,
  focus floor, UTC daily cap/reset, minimum counted time, streaks, every XP tier.
- Full camelCase SoloSegmentRecord and SoloSessionRecord output shapes; local
  material ID preservation; additive 50/30/20 score components and ungraded time.
- Token scheme, invalid/expired/revoked/disabled users, verification outages,
  Admin check_revoked argument, production guards, explicit/loopback-only dev auth,
  duplicate Authorization headers, cross-user material/session/room denial.
- Input types/unknown score fields, page and summary bounds, streamed/declared/file
  body bounds, body timeout, no-body transitions, multipart field/file counts,
  invalid/empty/binary/oversized TXT, encrypted/scanned/over-page/valid PDF, parser
  timeout and capacity, rate quotas shared between instances, sanitized errors/logs.
- Session clock/pause/resume/abandonment/expiry, one active session, immutable
  replays/conflicts, provider failure recovery, lease replacement/late-result races,
  concurrent start/finish, exactly-once progression, transaction rollback.
- Ranked host/member/guest/count/capacity checks, frozen shared material access,
  member session settings/replays, concurrent final settlement, zero-sum signed RP,
  deadline and absent-member forfeiture, atomic settlement rollback/replay.
- **Real Groq SDK** HTTP serialization, context page numbers/JSON mode/token cap,
  schema retry, bounded 401/408/429/5xx/timeout failures using MockTransport.
- **Real Firestore SDK** protobuf serialization and transaction runner against a
  mocked RPC layer: read-before-flush buffering, abort/retry, solo progression and
  multi-profile ranked settlement; no credential-based server connection.
- Firebase Storage original/parsed paths, independent worker readback via the blob
  adapter, partial-write cleanup and explicit failure (never a memory fallback).
- Maximum checkpoint count, 300-page counts, worst-case four-byte Unicode grading
  fields, receipts and terminal result encode to **<900,000 protobuf bytes** in the
  private session, retaining headroom below the 1 MiB document boundary.

## Remaining owner/integration boundaries (first-pass items reconciled below)

- No real Firebase Admin/Groq credentials: live Firebase IAM, project setup,
  transaction contention semantics, bucket access, token revocation and live model
  validity/quality remain owner smoke gates described in README.md.
- Dockerfile is nonroot UID/GID 10001 with healthcheck; image build/run was not
  possible because Docker is absent. Python launcher/TCP/parser smoke did run.
- Security rules, index exemptions, Android integration/build/device lifecycle,
  CI orchestration and signing are coordinated outside backend ownership. Deploy
  the security agent's deny rules before enabling progression endpoints publicly.
- No automatic material/account-erasure retention job. The maintenance CLI supports
  scheduled deadline settlement; provisioning the private scheduler is still an
  owner task. Battles also settle on finish or member `/settle`. Uploads need orphan
  reconciliation on ambiguous failures. Policies and limits are in API_POLICY.md.
- No claim of proof-of-study, deterministic live LLM grading, immutable dependency
  hashes/base-image digest, or production multi-worker load validation.

## Complete changed-file inventory

All paths below are relative to backend/; ignored .venv/cache files are excluded.

```text
.dockerignore
.env.example
.gitignore
API_POLICY.md
Dockerfile
README.md
VERIFICATION.md
authentication.py
config.py
constants.py
grading.py
healthcheck.py
main.py
materials.py
models.py
parse_worker.py
persistence.py
pyproject.toml
requirements-dev.txt
requirements.txt
scoring.py
server.py
service.py
maintenance.py
tests/conftest.py
tests/emulator_smoke.py
tests/smoke_http.py
tests/test_grading.py
tests/test_main.py
tests/test_persistence.py
tests/test_rooms.py
tests/test_sessions.py
tests/test_maintenance.py
```
