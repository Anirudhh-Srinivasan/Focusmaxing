# Contributing

## Development contract

Preserve Kotlin/Compose/MVVM, Firebase Auth/Firestore/Storage and Python/FastAPI/Groq.
Read [ARCHITECTURE.md](ARCHITECTURE.md), [BETA_API_CONTRACT.md](BETA_API_CONTRACT.md)
and [backend/API_POLICY.md](backend/API_POLICY.md) before changing cross-boundary
models. Keep protocol changes additive or update both platforms/tests together.

Work on a feature branch; use focused conventional commits (`feat:`, `fix:`,
`test:`, `docs:`, `chore:`). Do not mix someone else's uncommitted changes into a
commit. No force-push/main release automation. Pull requests should include the
user-visible result, actual verification commands/output, known limitations and
any scoring/privacy/data-migration impact. Do not claim an emulator/mock is live QA.

## Setup and checks

Use JDK 17/21, Android SDK 36/build-tools 35.0.0, Python 3.11 on Linux, Node 22 and
Java 21 for emulators. Follow README setup; use ignored local.properties and
backend/.env. No global configuration changes are necessary.

From the repository root:

```bash
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
./gradlew :app:testDebugUnitTest -PFOCUSMAXXING_DEMO_MODE=true
python scripts/check_repository.py
git diff --check
```

From `backend/` after installing `requirements-dev.txt` in `.venv`:

```bash
.venv/bin/python -m ruff check .
.venv/bin/python -m ruff format --check .
.venv/bin/python -m pytest -q
.venv/bin/python -m pip check
.venv/bin/python -m pip_audit
.venv/bin/python tests/smoke_http.py
```

From `security-tests/` after `npm ci --ignore-scripts --no-audit --no-fund`:

```bash
npm test
./node_modules/.bin/firebase emulators:exec --config ../firebase.json --project demo-focusmaxxing-security --only firestore,storage "PYTHONPATH=../backend ../backend/.venv/bin/python ../backend/tests/emulator_smoke.py"
```

Use the narrowest relevant check first, then full gates. Add tests for failure,
denied access, concurrency/replay and lifecycle/account switches, not only happy
paths. Never suppress/delete tests or weaken rules to make integration pass. No
production fallback mocks. The checked-in JUnit suite does not replace device QA.

## Security and data

- Never commit `.env`, Firebase Android config, Admin JSON, keystores/passwords,
  signed/generated outputs, private material, tokens, logs or local SDK paths.
- Never add progression write paths to Android. Client profile creation is exactly
  zero-initialized and rules-bound. Backend must validate identity/ownership/state.
- Keep usernames/profile directory fields non-sensitive. No email in public profiles.
- Never log uploaded documents, recall answers, Authorization headers or credential
  errors with raw values. Use route templates/request IDs and safe error messages.
- No public Storage URLs or download tokens. Material sharing is frozen-member-only.
- Don't change XP thresholds/RP/DawgScore silently. Document the policy and update
  Kotlin/Python boundary vectors. Rank tiers remain XP-based.
- Use only loopback **demo** emulators. Don't run tests against an owner's project.
- Real credentials are managed outside Git; prefer workload identity/secret mounts.

CI runs on pushes/PRs without production secrets. The manual beta packaging job
requires protected environment approval/configuration and creates review artifacts
only. Publishing and infrastructure changes require explicit owner authorization.

## Dependency/build changes

Keep pinned Gradle/Kotlin/AGP compatible. Verify wrapper SHA-256/checksum from Gradle
before upgrades. Keep GitHub Actions SHA-pinned and review Dependabot changes.
Python direct dependencies and npm lockfile are tested; Python transitive packages
and Docker base image are not hash/digest locked yet. Audit and reverify before
distribution. Do not bulk-upgrade UI/Firebase SDKs solely to eliminate lint notices.
No lint baseline or warning suppression is part of this beta.
