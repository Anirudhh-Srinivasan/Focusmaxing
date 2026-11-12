# Focusmaxxing architecture

## Boundaries and ownership

The existing Kotlin/Compose + Firebase + Python/FastAPI/Groq stack is retained.
`FocusmaxxingApplication` owns one `AppContainer`; auth repositories survive
Activity recreation. Compose navigation hosts account-keyed ViewModels, disposed
on account changes. Kotlin `StateFlow` exposes loading/errors/results; repositories
separate Firebase listeners, server commands and explicit debug-only demos.

| Concern | Authority | Persistence |
| --- | --- | --- |
| Authentication/account linkage | Firebase Auth | Firebase Auth |
| Unique username/initial profile | Firestore atomic client transaction + restrictive rules | `usernames`, `users` |
| Waiting-room join/leave/host transfer | Client transaction + rules | `rooms`, `rooms/*/players` |
| Friendship consent | Recipient transaction + rules | `friendRequests`, reciprocal `users/*/friends` |
| Session clock/checkpoint receipts/awards | FastAPI Admin transaction | private `backendSessions`, `backendUsers` |
| Recall grade | Groq with server-selected material context | immutable checkpoint receipt |
| XP/RP/streak/rank/history | FastAPI transaction only | `users`, `users/*/sessions` |
| Original/parsed material | FastAPI authorization + Admin Storage | private `backend/materials/*` objects |
| Reader position and retry intent | Android account-scoped private files/preferences | device, excluded from backup |

No client can write trusted history/progression. All Firebase client Storage access
is denied: ranked files pass through the authorized backend; no public URLs/tokens
are generated. Firestore profile documents are an authenticated directory, not
private email/account records. Never add PII to readable directory documents.

## Data flow

```mermaid
sequenceDiagram
    participant A as Android
    participant F as Firebase Auth / Firestore
    participant B as FastAPI
    participant S as Private Storage
    participant G as Groq
    A->>F: sign in / claim username atomically
    A->>B: upload material + Firebase ID token
    B->>B: size/type validation, isolated extraction
    B->>S: original + parsed pages
    B->>F: private material metadata
    A->>B: stable session UUID + commitment
    B->>F: one-active-session pointer + server start time
    A->>B: pause at checkpoint, stable checkpoint ID + recall
    B->>F: lease/reserve checkpoint, freeze server active time
    B->>G: selected pages + untrusted learner recall
    G-->>B: validated JSON grade
    B->>F: save immutable receipt + validated segment
    B-->>A: authoritative segment/result
    A->>B: finish / abandon
    B->>F: atomic profile + history + terminal session (+ room settlement)
    F-->>A: profile/history/room listeners
```

## Session state machine

Android setup → countdown → reader → paused/checkpoint → segment result → reader
or final results. Backend session state is `running`, `paused`, `finished`.
Android always pauses on backgrounding/process recovery, reconciles with server
time, and resumes only explicitly. Recall and result screens do not accrue study
time. Failed network commands keep durable retry intent; a pending pause is shown
as unconfirmed. Start/checkpoint IDs and answers are saved before sending.

Server computes active time only from its clock, capped at commitment. A per-UID
pointer enforces one active session. `GET /sessions/active` permits owner-only
discovery if a local UUID is lost; explicit Android recovery abandons it and keeps
graded work. Cross-device reader reconstruction is not implemented.

Checkpoint validation binds owner, material, page bounds, selected range and
idempotency fingerprint. A short transaction reserves a lease; provider work is
outside the transaction; a second transaction commits if lease ownership remains.
Replay returns the same receipt without grading/XP again. Expired leases are
recoverable, and failed grades release their lease. Pages cannot earn XP twice in
one session. Final profile/history/terminal writes happen atomically.

Firestore transaction writes are buffered until every read/query has completed,
so a room settlement can read several profiles while satisfying the SDK's
read-before-write constraint. Transaction callbacks are retry-safe and contain no
AI/file I/O. Private large fields are exempted from indexing.

## Ranked state machine

Waiting rooms contain at most three members. Client joins/leaves must update both
membership and count atomically. Last host deletes the room and own membership;
otherwise host transfers to an existing remaining member. Rules reject orphan
membership, spoofed player identity and over-capacity concurrent joins.

Only the host can ask FastAPI to start a ranked battle. Server requires 2–3
non-guests, freezes members/material/objective/duration/start page, and changes
`waiting` → `studying`. Client mutation/deletion of frozen rooms is denied. Every
frozen member downloads the same original bytes and starts a server-bound member
session; no individual material override is accepted. Each member can finish or
forfeit once. All-finished or expired deadline permits one atomic RP settlement
and `finished` status. Deadline is duration plus 30 minutes' grace; settlement is
triggered by finish, explicit `/settle`, or the tested private maintenance CLI.
An external scheduler can invoke the CLI; none has been provisioned here.

See [backend/API_POLICY.md](backend/API_POLICY.md) for RP, eligibility and clocks.
XP tiers are unchanged; DawgScore and RP are distinct from the legacy XP formula.

## Backend hardening and operations

- Boundary middleware validates auth before buffering/parsing bounded request
  bodies, rejects duplicate auth headers, caps multipart/JSON input and slow bodies.
- Firebase token verification checks revocation. Development identity is explicit,
  loopback-only and prohibited in production; emulators/memory are prohibited there.
- Shared Firestore UID quota bounds requests across workers. Upload/parser/Groq
  semaphores bound per-worker resource use; edge-level unauthenticated quotas remain
  an infrastructure requirement.
- PDF parsing runs in a subprocess with timeout, CPU/address-space/open-file/core
  limits and no inherited credential environment. This is a resource boundary, not
  a general-purpose OS security sandbox; deploy with a nonroot container and quotas.
- Provider JSON is strictly validated, with bounded retry/timeout/context/output.
  Material/recall are explicitly untrusted prompt data. Prompt injection and model
  grading bias remain risks, not solved security properties.
- Private originals/parsed pages use Firebase Storage, shared across workers.
  Upload publishes metadata after both blobs exist. Storage+Firestore are not a
  single cross-service transaction: failure/orphan reconciliation needs operations.
- Structured request logs contain generated request ID, route template, method,
  status and duration, never raw tokens/material/summary or query strings.
- `/health` is liveness. `/ready` probes Firestore/bucket metadata and grader
  configuration, not a paid Groq completion. No secrets in health responses.

## Validation and remaining boundaries

Android unit tests validate ViewModels/retry/lifecycle/protocol, not real device
framework behavior. Security tests use actual Firestore/Storage emulators. The
Python persistence smoke uses actual SDK transactions/object APIs plus injected
test auth/AI; production IAM/revocation and paid Groq grading remain owner tests.
Rules are a client boundary; Admin credentials bypass them and need restricted
IAM. Authenticated client correctness cannot establish that a human was studying.

## Repository map

```text
app/src/main/java/com/topdawg/focusmaxxing/
  data/          repositories, backend transport, container, shared models
  navigation/    auth/account navigation
  screens/       Compose journeys, existing dark pixel visual identity
  solo/          lifecycle, private material/session storage, scoring display
  viewmodels/    auth, home, lobby, friends state
backend/
  main.py        API, boundary middleware, app dependencies
  service.py     authoritative session/room state machine
  persistence.py Firestore transactions and private Firebase Storage
  scoring.py     deterministic legacy XP, DawgScore, ranks, RP
  grading.py     Groq SDK and structured response validation
  materials.py / parse_worker.py  bounded document ingestion
security-tests/  real emulator allow/deny suite
.github/         CI, manual signed packaging, dependency updates
```
