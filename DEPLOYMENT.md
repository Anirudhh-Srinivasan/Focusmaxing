# Deployment and beta distribution runbook

**Nothing in this branch has been deployed or published.** Commands below are for
the owner after creating accounts/credentials and reviewing the changes. Replace
uppercase placeholders. Use a separate test Firebase project before production.

## 1. Review legacy data and Firebase configuration

Enable Email/Password, Google and Anonymous Auth. Register the Android package and
debug/release certificate SHA-1/SHA-256. Configure OAuth consent/web client and any
test-user restrictions. Download fresh `app/google-services.json` after changes.
Enable Firestore and create the private Storage bucket; confirm the actual bucket
name (do not assume its suffix). Configure spending alerts/quota budgets.

The old app permitted client-awarded XP and history. **Do not treat existing
progression as trustworthy automatically.** Back up legacy data and decide whether
to reset beta test accounts or migrate only validated progression. Existing
nonconforming profiles/rooms may be read but cannot pass new write rules. Do not
silently delete or blanket-reset owner data. Close/archive old rooms before
enforcing the new strict waiting-room schema.

Review `firestore.rules`, `storage.rules`, `firestore.indexes.json`, and run the
146-test emulator suite first. Exempt private large session maps from indexing;
the included composite index supports the scheduled deadline query.

From `security-tests/`:

```bash
npm ci --ignore-scripts --no-audit --no-fund
npm test
# Owner action: opens a login and deploys configuration to YOUR project.
./node_modules/.bin/firebase login
./node_modules/.bin/firebase deploy --project YOUR_FIREBASE_PROJECT_ID --config ../firebase.json --only firestore:rules,firestore:indexes,storage
```

Storage has no public client access; sharing uses authorized FastAPI downloads.
Rules cannot revoke a pre-existing public bearer download URL or public bucket IAM.
Remove old download tokens/public grants through the console/Admin tooling before
accepting private study material. Do not put sensitive data in `users` directory docs.

## 2. Provision backend identity and environment

Prefer workload identity/ADC. Otherwise supply an Admin JSON secret via a mounted
`GOOGLE_APPLICATION_CREDENTIALS` file or `FIREBASE_SERVICE_ACCOUNT_JSON`; never in
the image/Git/Android. Identity needs Firestore transactional access, Storage object
CRUD and bucket metadata read, and Firebase Auth user/token-revocation permissions.
Validate least-privilege permissions in the actual project; rules do not limit Admin.

Set variables from `backend/.env.example` in your host's secret manager:

```text
APP_ENV=production
DEV_AUTH=0
STORE_BACKEND=firebase
HOST=0.0.0.0
PORT=<platform port, default 8000>
WEB_CONCURRENCY=1
FIREBASE_PROJECT_ID=<owner project>
FIREBASE_STORAGE_BUCKET=<actual bucket name>
GROQ_API_KEY=<secret>
GROQ_MODEL=<model supported by owner's Groq account>
```

Production rejects memory storage/dev auth/emulator environments and missing
required configuration. `/ready` checks dependencies/config, not a paid AI call.
Verify a real Groq completion with throwaway material and review factual grading,
latency and cost. Set edge body limits (20 MiB file plus multipart overhead),
unauthenticated rate limits, HTTPS-only ingress, log redaction and memory/CPU quotas.

## 3. Build/run backend or deploy on Railway

```bash
docker build -t focusmaxxing-backend ./backend
docker run --rm --env-file backend/.env -p 8000:8000 --memory=1g --cpus=2 --pids-limit=128 --read-only --tmpfs /tmp:rw,noexec,nosuid,size=64m focusmaxxing-backend
```

Supply credential mount/workload identity appropriate to your platform. Do not
publish `.env` or bind development-auth servers to the internet. The image runs
UID/GID 10001. Keep one worker initially; parser children are bounded but memory
must cover worker/parser concurrency. Pin the base-image digest for release.

Railway is a supported **configuration target, not a verified live deployment**:
create a service from the reviewed branch, root directory `/backend`, Dockerfile
builder, secrets above, readiness `/ready`, and an HTTPS domain. The Docker launcher
honors `$PORT` and disables raw access logs/proxy-header trust. Docker's liveness
probe is `/health`. Use staging first. Verify restart/cross-worker material and
receipt persistence, 401/403/429 behavior, health/readiness and real grading before
setting the Android HTTPS base URL.

## 4. Deadline scheduler and privacy operations

The app can settle via finish or `/rooms/{code}/settle`. A tested maintenance CLI
also settles overdue rooms even if nobody returns. Run inside the backend image
or the same configured Python environment, with the backend's Admin identity:

```bash
python maintenance.py --limit 100           # dry-run, no progression writes
python maintenance.py --apply --limit 100   # owner-authorized settlements
```

Provision a private scheduler/cron job (for example every five minutes). No public
maintenance HTTP endpoint exists. Monitor nonzero exit status/`failed` count and
re-run bounded batches until backlog is clear. Settlement is idempotent. The CLI
does not automatically load `.env`; inject the deployment environment explicitly.

No arbitrary retention interval has been invented. Before public use define
material/account erasure/retention policy, implement/schedule safe deletion and
orphan-blob reconciliation with backup/legal requirements, and publish a privacy
notice covering Groq processing. Never TTL-delete active sessions/receipts/material
references. These privacy operations remain a code/operations gap, not a claim of
completed account deletion.

## 5. Build and sign Android beta

Set the real Android inputs in ignored `local.properties` or environment as in the
README. Never enable demo/development flags for release. Provide an **existing**
keystore using all four optional signing variables from root `.env.example`.
Prefer a secret manager/inherited environment rather than terminal command-line
password arguments. All-or-none validation rejects partial signing configuration.

```bash
./gradlew :app:validateReleaseConfiguration
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
./gradlew :app:testReleaseUnitTest :app:lintRelease :app:assembleRelease :app:bundleRelease
```

Outputs: `app/build/outputs/apk/release/` and `app/build/outputs/bundle/release/`.
With signing variables unset the release is unsigned, not distributable. With a
configured existing keystore Gradle signs it. Verify the final APK with the SDK's
`apksigner verify --verbose --print-certs PATH_TO_APK`, compare the certificate with
Firebase, and install the exact signed candidate on tester devices. Register Play
App Signing certificates separately if applicable. Never commit generated outputs.
Version is `1.0.0-beta.1`, versionCode 1; increment versionCode before each upload.

## 6. Manual GitHub packaging / distribution

After reviewing/pushing this branch, run **Beta quality gates** and verify every
hosted job, including Docker. Create a protected GitHub environment named `beta`
with required owner reviewers. Do not put production secrets in PR workflows.

Environment variables: `FOCUSMAXXING_BACKEND_URL`,
`FOCUSMAXXING_GOOGLE_WEB_CLIENT_ID`.

Environment secrets: `FIREBASE_ANDROID_CONFIG_BASE64`, `ANDROID_KEYSTORE_BASE64`,
`FOCUSMAXXING_KEYSTORE_PASSWORD`, `FOCUSMAXXING_KEY_ALIAS`,
`FOCUSMAXXING_KEY_PASSWORD`. Encode the existing files in base64 locally; base64 is
not encryption. The workflow materializes them with restricted permissions,
disables release Gradle caching, runs checks, uploads signed APK/AAB for seven days,
then removes temporary inputs. Generated Android keys are never created for you.

Dispatch **Package signed beta for owner review** on the reviewed branch. It
depends on the reusable quality workflow. No Google Play/Firebase App Distribution
upload/deployment happens automatically. Review/install the artifact, complete
[BETA_HANDOFF.md](BETA_HANDOFF.md)'s device checks, then upload manually to your
chosen internal testing track or Firebase App Distribution account. Confirm tester
consent/privacy notice and crash-report handling before inviting real students.
