# Focusmaxxing · V1 Beta

**Turn studying into a ranked multiplayer game.** A Top Dawg Enterprise Android
application: commit to an objective, study your material, prove recall, earn XP,
and compete with your friends.

**Status:** beta implementation and local automated verification, **not a published
or production-certified release**. Firebase/Groq credentials, signed release and
multi-device acceptance testing are owner gates. See [V1_ROADMAP.md](V1_ROADMAP.md)
and [BETA_HANDOFF.md](BETA_HANDOFF.md) for evidence and outstanding work.

## What is implemented

- Email/password, Google Credential Manager and anonymous sign-in; atomic unique
  usernames, session restoration, guest linking while preserving the UID.
- PDF/TXT import into account-scoped private storage; objective, start page,
  25/45/60/90-minute timer, pause/resume, background pause, process recovery.
- Timed recall checkpoints, Groq grading, server-validated score breakdown,
  idempotent XP awards, streaks, XP rank progress and recent history/results.
- Three-person public/private rooms, invite codes, transactional capacity and
  membership, host handoff, ranked start with 2–3 registered members.
- Frozen ranked settings and **identical original material for every player**,
  server-owned results, forfeits/deadline settlement and signed zero-sum RP.
- Friend requests/accept/decline/removal, profiles and deterministic **friends XP
  leaderboard**. A global leaderboard and RP-based rank tiers are not implemented.
- Lost-local-state recovery: explicitly end an unfinished server session, retain
  graded work, and free the account's one-active-session slot.

Real builds **fail closed** without configuration. Simulated grading and local
repositories require explicit **debug demo mode**, visibly labeled, with no real
ranked awards. A successful demo is not a Firebase/Groq integration test.

## Architecture and stack

```mermaid
flowchart LR
    UI[Android · Kotlin / Compose] --> VM[MVVM / StateFlow / repositories]
    VM --> Auth[Firebase Authentication]
    VM -->|profile / rooms / friends / history listeners| DB[(Cloud Firestore)]
    VM -->|Firebase Bearer token| API[Python / FastAPI]
    API -->|verify token + revocation| Auth
    API -->|authoritative transactions| DB
    API -->|private original + parsed materials| Storage[(Firebase Storage)]
    API --> Parser[Resource-limited pypdf subprocess]
    API --> Groq[Groq recall grading]
```

Android: Kotlin 2.0.21, Compose/Material 3, Navigation, coroutines, serialization,
OkHttp, Firebase Android SDKs; API 26 minimum / compile and target 36. Gradle 8.11.1,
AGP 8.10.1, Java 17+ (CI uses 21). Backend: Python 3.11, FastAPI/Pydantic, Firebase
Admin and Google Firestore/Storage SDKs, Groq and pypdf. Android JUnit/coroutine
tests, Python pytest/Ruff, Node 22 Firebase rules emulator tests.

See [ARCHITECTURE.md](ARCHITECTURE.md), [BETA_API_CONTRACT.md](BETA_API_CONTRACT.md)
and [backend/API_POLICY.md](backend/API_POLICY.md).

## Screenshots

| Screen | Capture status |
| --- | --- |
| Onboarding and Home | Placeholder — capture from a configured device |
| PDF reader and recall checkpoint | Placeholder — capture from a configured device |
| Ranked lobby and DawgScore results | Placeholder — capture from a configured device |

No product screenshots or deployment URLs are fabricated.

## Clone and build Android

```bash
git clone https://github.com/Anirudhh-Srinivasan/Focusmaxing.git
cd Focusmaxing
# Install Android Studio, JDK 17/21, SDK platform 36 and build-tools 35.0.0.
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

Set `sdk.dir` in ignored `local.properties` or use `ANDROID_HOME`. Do not commit
machine-specific SDK paths. A build without Firebase succeeds but displays a
configuration error at runtime; it never pretends authentication succeeded.

**Credential-free UI preview:** with no `app/google-services.json`, run:

```bash
./gradlew :app:assembleDebug -PFOCUSMAXXING_DEMO_MODE=true
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

This uses local volatile accounts and simulated recall; no server/RP. Omit the
flag for real builds. Do not package a demo as the public beta.

### Firebase and real Android configuration

1. Register package `com.topdawg.focusmaxxing` in your Firebase project. Enable
   Email/Password, Google and Anonymous providers. Register debug/release SHA-1
   and SHA-256 (`./gradlew signingReport`) and configure the Google OAuth web client.
2. Create Firestore and a private Firebase Storage bucket. Deploy all rules and
   index exemptions; review legacy data first (see [DEPLOYMENT.md](DEPLOYMENT.md)).
3. Put the downloaded Android configuration in ignored `app/google-services.json`.
4. Add these public build inputs to ignored `local.properties` (retain `sdk.dir`):

   ```properties
   FOCUSMAXXING_BACKEND_URL=https://YOUR_HTTPS_HOST
   FOCUSMAXXING_GOOGLE_WEB_CLIENT_ID=YOUR_WEB_CLIENT_ID
   ```

   These are placeholders, not working endpoints. Values resolve as Gradle `-P`
   property → environment → `local.properties`. Root [.env.example](.env.example)
   lists build/signing inputs; Gradle does not automatically load `.env`.
5. Provision backend-only credentials below. Never embed Groq/Admin keys in Android.

Local backend: debug-only `FOCUSMAXXING_DEVELOPMENT_MODE=true` permits HTTP to
localhost/emulator only. Use `adb reverse tcp:8000 tcp:8000` with
`http://localhost:8000`, or `http://10.0.2.2:8000` on the Android emulator. Real
Android still sends Firebase tokens. Use backend `APP_ENV=development, DEV_AUTH=0`
for 120-second integration sessions; ranked UI retains production durations.

## Backend setup and tests

```bash
cd backend
python3.11 -m venv .venv
.venv/bin/python -m pip install --upgrade pip==26.3 setuptools==84.2.1
.venv/bin/python -m pip install -r requirements-dev.txt
cp .env.example .env
# Supply Firebase project/bucket, Admin identity and Groq key in .env/secret manager.
.venv/bin/python -m uvicorn --env-file .env main:app --host 127.0.0.1 --port 8000 --no-access-log --no-proxy-headers
```

Required production configuration: `APP_ENV=production`, `DEV_AUTH=0`,
`STORE_BACKEND=firebase`, `FIREBASE_PROJECT_ID`, `FIREBASE_STORAGE_BUCKET`,
`GROQ_API_KEY`, and Admin Application Default Credentials/workload identity (or
secret `FIREBASE_SERVICE_ACCOUNT_JSON`). `GROQ_MODEL` is configurable; availability
must be checked with the owner's account. Health: `GET /health`; dependency
readiness: `GET /ready` (does not prove live Groq grading).

From `backend/`:

```bash
.venv/bin/python -m pytest -q
.venv/bin/python -m ruff check .
.venv/bin/python -m ruff format --check .
.venv/bin/python -m pip check
.venv/bin/python -m pip_audit
.venv/bin/python tests/smoke_http.py
```

See [backend/README.md](backend/README.md) for auth, resource limits, API policies,
Docker/Railway deployment, credential handling and live smoke instructions.

### Firebase rules and real persistence emulator checks

With Node 22, Java 21 and backend dependencies installed:

```bash
cd security-tests
npm ci --ignore-scripts --no-audit --no-fund
npm test
./node_modules/.bin/firebase emulators:exec --config ../firebase.json --project demo-focusmaxxing-security --only firestore,storage "PYTHONPATH=../backend ../backend/.venv/bin/python ../backend/tests/emulator_smoke.py"
```

The second command exercises actual Google Firestore/Storage SDKs and concurrent
settlement, with injected auth/AI only. These tests cannot reach production: the
demo project and loopback emulator environment are guarded. The Storage emulator
does not implement the production bucket-metadata readiness probe; its expected
`/ready` result is 503. Rules tests separately validate client allow/deny behavior.

## Scoring and progression

**DawgScore = 50% completion + 30% recall + 20% consistency** (0–100), calculated
from server time, server-graded checkpoints and server-observed long pauses.
Recall is time-weighted; ungraded active time contributes zero. A pause lasting
30+ seconds counts once, including time at a checkpoint. See the precise policy
and limitations in [backend/API_POLICY.md](backend/API_POLICY.md).

Established XP is preserved: reflected-page words, maximum 400 WPM, minimum 45
recall, interruption factor, maximum 600 XP/day and minimum 10 minutes counted.
Dates use UTC on the server. Existing DawgRank XP boundaries remain Bronze 0,
Silver 1,000, Gold 2,500, Platinum 5,000, Diamond 9,000, Master 15,000,
Grandmaster 25,000. There were no established RP thresholds/formula: beta uses
documented signed zero-sum pairwise DawgScore transfers, **not invented RP tiers**.
Negative RP is allowed; ties transfer zero. Forfeits have zero competitive score.

## CI and beta distribution

[`.github/workflows/ci.yml`](.github/workflows/ci.yml) checks Python lint/tests/audit,
Android build/unit tests/lint, Firebase rules and persistence emulators, and Docker
build/nonroot smoke. Actions are pinned by SHA. It needs no production secrets.
Hosted workflow execution is not claimed until the branch is pushed and Actions
runs. Dependabot configuration covers the existing ecosystems.

[`.github/workflows/beta-package.yml`](.github/workflows/beta-package.yml) is a
manual, protected-`beta`-environment signed APK/AAB packaging workflow. It runs
quality gates first and uploads review artifacts only—**no deployment or store
publication**. Supply an existing keystore; no signing credentials are generated.
See [DEPLOYMENT.md](DEPLOYMENT.md) for exact owner configuration and commands.

## Known limitations / release gates

- Live Groq grading quality/key/model, Firebase IAM/revocation and multi-device
  Android integration are not verified without the owner's external setup.
- Backgrounding pauses study. Server cannot know about a process kill or offline
  pause until a request arrives; no claim of tamper-proof human behavior is made.
- Erased local material/session state can be explicitly abandoned/reconciled, not
  fully reconstructed into a resumable reader on a fresh device.
- Deadline settlement is request-driven or via the tested maintenance CLI; an
  external scheduler is not provisioned. Retention,
  material deletion/account erasure and orphan reconciliation jobs remain open.
- No OCR for scanned PDFs, global leaderboard, password reset screen, email
  verification gate, or server-detected plagiarism/AI-generated recall.
- Release signing/positive release validation, hosted CI and Docker execution must
  be verified in their intended environment. See the handoff for actual results.

Contributions: [CONTRIBUTING.md](CONTRIBUTING.md). Device checks:
[BETA_HANDOFF.md](BETA_HANDOFF.md). Product/privacy acceptance remains with the owner.
