# Focusmaxxing backend V1 beta

FastAPI + Firebase Admin Firestore/Storage + Groq. Production progression has one
source of truth: Firestore transactions. Materials survive worker changes and
restarts in private Firebase Storage. There is no implicit memory/fake fallback.

Read `API_POLICY.md` for exact Kotlin fields, endpoint extensions, legacy XP,
50/30/20 DawgScore, transparent zero-sum RP, timing and replay policies.

## Local setup and checks

Run from `backend/` using Python 3.11 on Linux (PDF sandbox uses POSIX resource
limits). The ignored `.venv` is local tooling, not an artifact to commit.

```bash
python -m venv .venv
.venv/bin/python -m pip install --upgrade pip==26.3 setuptools==84.2.1
.venv/bin/python -m pip install -r requirements-dev.txt
.venv/bin/python -m pytest -q
.venv/bin/python -m ruff check .
.venv/bin/python -m ruff format --check .
.venv/bin/python -m pip check
.venv/bin/python -m pip_audit
```

Direct dependencies and the Google persistence SDKs are pinned to resolved,
tested versions. Transitive resolution is checked by pip/audit; this is not a
hash-locked supply-chain artifact. Re-resolve/audit at release and pin the image
digest in the deployment system. No audit tool establishes absolute safety.

Copy `.env.example` locally and fill Firebase project/bucket and Groq secrets via
your secret manager. `.env` is not automatically loaded by app imports. Explicit
local invocation:

```bash
.venv/bin/python -m uvicorn --env-file .env main:app --host 127.0.0.1 --port 8000 --no-access-log --no-proxy-headers
```

Production settings are defaults. To use local development auth set
`APP_ENV=development`, `DEV_AUTH=1`, `HOST=127.0.0.1`; send explicit
`X-Dev-User: <uid>`. Only loopback requests are accepted, and launch without proxy
header trust. Keep STORE_BACKEND=firebase to work with actual account profiles.
`STORE_BACKEND=memory` is an explicit volatile development/test tool only; it does
not create fake profiles or fake grades. Unit tests explicitly inject their own
stores/profiles/grader. No production service ever falls back after an error.

## Production deployment

1. Provision the owner's Firebase project: Firestore, private Firebase Storage
   bucket, enabled Auth providers; Groq key and selected model availability.
2. Configure `APP_ENV=production`, `DEV_AUTH=0`, `STORE_BACKEND=firebase`,
   `FIREBASE_PROJECT_ID`, `FIREBASE_STORAGE_BUCKET`, `GROQ_API_KEY`, optional
   `GROQ_MODEL`, `HOST=0.0.0.0`, `PORT`, `WEB_CONCURRENCY` (start with 1).
   Production refuses development stores/auth and Firebase emulator variables.
3. Prefer workload identity / Application Default Credentials; alternatively mount
   a secret `GOOGLE_APPLICATION_CREDENTIALS` file or inject full secret
   `FIREBASE_SERVICE_ACCOUNT_JSON`. Never bake keys into the image. Identity needs
   Firestore transaction access, Storage object CRUD/bucket metadata read, and
   Firebase Auth token verification/revocation/user-read permissions. Validate
   least-privilege IAM in the owner project; it was not credential-tested here.
4. Deploy with HTTPS ingress, body/header/request rate limits, memory/CPU quotas,
   synchronized server time and access-log redaction. Limit unauthenticated traffic
   at the edge; application per-UID quota begins after token verification.
5. Build context **backend**, using the included nonroot Dockerfile:

   ```bash
   docker build -t focusmaxxing-backend ./backend
   docker run --rm --env-file backend/.env -p 8000:8000 --memory=1g --cpus=2 --pids-limit=128 --read-only --tmpfs /tmp:rw,noexec,nosuid,size=64m focusmaxxing-backend
   ```

   Workload-identity/credential mounts must be supplied for your platform. Image
   runs UID/GID 10001, supports `$PORT`, caps concurrency and gracefully shuts down.
   Start with one worker; each parser child has a 512 MiB address-space ceiling, so
   size total container memory for parallel parser/process overhead. Add workers
   only after measuring real workloads. Storage/Firestore are cross-worker.
6. Docker liveness checks `/health`. Configure platform readiness to `/ready`,
   which probes Firestore and bucket metadata and checks grader configuration.
   It does **not** spend tokens or assert Groq key/model validity. Cap readiness
   polling at the load balancer; cache it there if necessary. Railway: root
   directory `/backend`, Dockerfile builder, readiness `/ready`, injected secrets.
7. Run the owner smoke below before exposing the Android base URL. API docs are
   disabled; structured application request logs include generated request ID,
   route template, status and duration only. Tokens/summaries/materials/raw query
   strings are not logged. Uvicorn access logging is disabled by `server.py`.

## Firestore/Storage integration

No client writes to any of these backend-owned locations:

| Path | Content |
|---|---|
| `backendSessions/{sessionId}` | private authoritative session, leases, checkpoint replay receipts, terminal result |
| `backendUsers/{uid}` | one-active-session pointer |
| `backendMaterials/{materialId}` | owner/page counts/content type; no extracted text |
| `backendRateLimits/{uid}` | shared bounded per-user fixed window/count |
| `backendHealth/probe` | optional missing document used by readiness read |
| `users/{uid}/sessions/{sessionId}` | final history, client owner-read only |
| `rooms/{code}` `battle*`/status transition fields | frozen settings, member/session IDs, outcomes and settlement |
| Storage `backend/materials/{materialId}/original` | original bytes, no public download token |
| Storage `backend/materials/{materialId}/parsed.json` | extracted page text array |

Client progression fields (`xp,dawgRank,rp,battlesPlayed,sessionsPlayed,streak,
lastCountedSessionDate,soloPointsDate,soloPointsToday`) must be immutable through
client rules after approved initialization. Waiting-room create/join/leave and
`rooms/{code}/players/{uid}` listeners remain Firebase client flows; rules must
freeze membership/room deletion at battle start. Ranked eligibility reads the
protected `users/{uid}.isGuest`; client rules prevent self-upgrading it
without real account linkage. A frozen member can retrieve shared material even
if the host disconnects. Never expose private backend collections or parsed text.

The root firestore.indexes.json excludes all private backend fields and large room
maps/history segments from indexing. History retains its `endedAtMs` ordering.
Deploy these exemptions alongside the rules before accepting public traffic.
The 32-checkpoint and 300-page caps bound encoded documents; small RPC mock tests
are not a substitute for validating worst-case index/document sizes in Firebase.

### Retention and cleanup

The former 3-hour process TTL is removed. Do not TTL-delete material metadata,
objects, active sessions or replay receipts while a session/room can reference
them. They currently have no automatic retention job. Provision explicit owner
retention/deletion policy; account erasure must delete original and parsed blobs,
private session/active/quota docs and history, and handle archived room references.
Blob writes and Firestore metadata are not cross-service atomic: upload publishes
metadata only after both blobs exist; partial blob failures attempt cleanup.
Ambiguous metadata-commit failures intentionally retain blobs for reconciliation.
Monitor `blob_cleanup_failed` and periodically reconcile unreachable blobs.

Deadline settlement has a tested private scheduling entrypoint:
`python maintenance.py --limit 100` (dry-run) or add `--apply` to commit. It uses
the normal deployment environment/Admin identity and the included composite room
index. Provision a private cron/scheduler; no unauthenticated maintenance endpoint
exists. See root DEPLOYMENT.md. This CLI does not delete material or accounts.

## Verification boundary / live owner smoke

Offline tests use an injected serializable in-memory transaction store, the **real
Google Firestore SDK with mocked RPC responses including abort/retry**, and the
**real Groq SDK serialized over httpx MockTransport**. PDF tests run the actual
isolated pypdf subprocess. An additional emulator smoke uses real Firestore/Storage
SDK persistence, identical-original downloads and concurrent settlement. Run the
command documented in the root README from security-tests/. Firebase's Storage
emulator lacks the bucket-metadata endpoint; production readiness therefore stays
503 there (object APIs work). No fake Firebase/Groq responses run in production.

No actual owner credentials or Groq key were available. Not live-verified: Firebase
IAM/real-project transaction contention/Storage bucket permissions and cross-replica
deployment, live token revocation, Groq key/model correctness/real quality and Android
device integration. Root security-tests verifies rules on actual emulators. Docker engine
availability/build status and exact offline results are recorded in `VERIFICATION.md`.

Owner smoke (use throwaway real accounts/project data):

1. Deploy security/index configuration and backend with real secrets; verify
   `/health` and `/ready`; invalid/revoked token fails and no error reveals secrets.
2. Authenticated upload a PDF/TXT; start a 1500-second session with stable UUID and
   local file ID; pause/resume; submit stable checkpoint ID. Check the live Groq
   request succeeds and response contains the complete segment. Retry it unchanged.
3. Route subsequent requests to another replica/restart the worker: the same
   material and checkpoint remain available, without reupload. Finish after active
   duration and concurrently replay finish; verify exactly one history/XP award.
4. Create/join waiting room through existing clients with 2–3 real non-guests;
   host starts; each frozen member downloads identical bytes and starts session;
   nonmembers cannot download/start. Finish/forfeit all; verify one atomic room
   settlement and signed zero-sum RP, then replay. Exercise `/settle` after deadline.
5. Verify Android history, profile XP/rank, scores and room listeners decode these
   fields. Test background pause, lost network response, restoration and expiry on
   real devices. Exercise resource/429/busy failures with acceptable UI retries.

Behavioral cheating remains possible: this service owns numbers and server clocks;
it cannot prove someone actually studied or that a recall summary is original.
