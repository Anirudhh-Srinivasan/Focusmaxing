# Firebase security rules and executable tests

## Run

From `security-tests/`:

```sh
npm ci --ignore-scripts --no-audit --no-fund
npm test
```

Prerequisites: Node 22 and Java 21 on `PATH`. Firebase CLI is pinned to 15.36.0.
Direct dependencies are exact versions and transitive dependencies are locked.
The first emulator launch downloads Firestore and Storage rules runtime jars.
No Firebase login, production project or service account is needed.

`npm test` starts **both** emulators using `../firebase.json`, executes the Node
test runner, propagates a failing exit code, and shuts down the emulators. Ports
8080, 9199, 4400, 4500 (and Firestore's websocket port 9150) must be available.
Tests use only `demo-focusmaxxing-security`. `test:rules` deliberately refuses to
run without loopback emulator environment variables; use it only inside an
already running emulator environment. Every test clears both emulators and seeds
fresh fixtures. Do not run against an emulator with data you need to retain.

## Verified result

Clean installation with `npm ci --ignore-scripts --no-audit --no-fund` succeeded.
The final `npm test` run exited **0** against real Firestore and Storage emulators:

| Suite | Passed |
| --- | ---: |
| Profiles and atomic username claims | 44 |
| Trusted sessions and backend-only collections | 16 |
| Waiting rooms, membership, private join transaction and battle protection | 48 |
| Friend requests, acceptance transitions and symmetric removal | 30 |
| Storage private material | 8 |
| **Total** | **146** |

**5 suites; 146 passed; 0 failed, skipped or cancelled.** Integration rerun: 12.32
seconds (excludes emulator startup), Node 22.23.3, Java 21, Firebase CLI 15.36.0,
Firestore emulator 1.22.0. Initial CLI 14.22.0/Java 17 checks also passed; the CLI
was upgraded after dependency audit found high/critical development-tool issues.
`@grpc/grpc-js` is explicitly overridden to compatible 1.14.7 to avoid vulnerable
Firestore SDK transitive pins. No application/runtime dependency was changed.
`npm audit --audit-level=high --omit=optional` exits 0: **0 high/critical; 14 moderate
transitive tooling findings remain** (OpenTelemetry, glob/minimatch, uuid and their
dependants). Do not use `npm audit fix --force` to downgrade Firebase or blindly
override incompatible majors. These are local test/deployment CLI dependencies,
not bundled Android/backend production dependencies; keep the emulators loopback.

A transaction-specific regression test first reproduced the private-room join
failure when self-membership probes were denied. Allowing only the caller's own
player-document get (with an existing parent room) fixed it; other-member reads
and private roster listing still fail before joining. The final full run includes
that regression test. These are SDK operations against loaded rules, not static
inspection or mocked allow/deny results.

## Schema and authority boundaries

Derived from `BETA_API_CONTRACT.md` and Android's `FirebaseRepositories.kt`,
`Models.kt`, and `FirebaseSoloRepository.kt`; checked again alongside the
independent Android/backend work on November 12, 2026.

### Profiles and usernames

- New `/users/{uid}` documents have exactly **10** fields: `username`, `isGuest`,
  `dawgRank`, `rp`, `xp`, `streak`, `battlesPlayed`, `sessionsPlayed`,
  `soloPointsToday`, `createdAt`. Rank starts at `Bronze`, all six numeric counters
  are integer zero, and `createdAt` is a server timestamp. Dates, claims, roles,
  scores and any other fields are forbidden at creation, including null extras.
- `/usernames/{normalizedName}` has exactly `uid`, `createdAt`. Both documents
  must be created atomically; neither may preexist. Names match
  `[a-z0-9_]{3,20}`. Reservations and usernames are immutable. Repeating a claim
  should return the existing profile without rewriting the reservation.
- Client updates may affect **only** their own `isGuest`, equal to the signed ID
  token's `firebase.sign_in_provider == 'anonymous'`. Missing provider claims fail
  closed. Linking must refresh the token before changing this flag. Future
  server-added fields remain immutable to clients and survive linking updates.
- Authenticated users can read profile directory documents and look up individual
  usernames, matching friend search/listeners. Username collection listing is
  denied. Profiles are directory-visible: do not put secrets on the profile doc.
- Session history `/users/{uid}/sessions/{sessionId}` is owner-readable and never
  client-writable. This includes deletes and writes bundled with profile awards.
  All other unspecified paths are denied, including the backend's concrete
  `backendSessions`, `backendMaterials`, `backendUsers`, `backendHealth` paths.

### Rooms and membership

- Waiting rooms have exactly **8** fields: `code`, `name`, `hostId`, `isPublic`,
  `capacity`, `playerCount`, `status`, `createdAt`. Codes match `[A-Z0-9]{6}`;
  names are nonblank strings of at most 100 characters; visibility is boolean.
  Capacity is always integer **3**, count is an integer in **1..3**, status is
  `waiting`, and initial count is exactly 1. The name bound is an explicit rules
   policy; Android's input is capped at 40 characters and repository validation is
   bounded to 100, matching rules.
- Player documents have exactly `uid`, `username`, `rank`, `joinedAt`. They are
  self-created with a server timestamp and the **current stored profile's**
  username/rank. A profile must exist before room creation/join. Clients cannot
  rewrite player records, even if a rank cache becomes stale after a server award.
- Room+host creation, membership+count increments and deletions+count decrements
  are inseparable atomic writes. A caller can change only their own membership.
  A host leaving a multi-member room must transfer to a different member present
  both before and after the write. Only the last host can delete a waiting room,
  simultaneously deleting their player document. No kicks or independent edits
  to room names, visibility, capacity or host are allowed by current client flows.
- These invariants preserve count/membership consistency starting from a valid
  room. Rules cannot count arbitrary subcollections or repair previously corrupt
  Admin/legacy data. Backend room start must independently compare actual member
  documents/count, require 2–3 non-guests, and freeze membership. Unexpected fields
  on a legacy waiting room fail closed for client mutations.
- Guests may enter waiting rooms, preserving the existing client behavior; only
  the backend can start ranked play and must reject guest participants.
- All client room/player mutations outside the exact waiting state are denied,
  including host deletion, joining and **battle leave**. Forfeit is an
  authoritative session finish with `abandoned: true` via the backend; it must not
  remove frozen membership. Backend deadline/settlement must cover disconnected
  or never-started members. These rules do not prove the API's forfeit behavior.
- Public-room discovery requires `where('isPublic', '==', true)`. Any signed-in
  user may fetch a room by its invite code, as Android does. Public room rosters
  are readable by signed-in users; private rosters require membership. A caller
  may get only their own player document before joining (including a missing doc),
  enabling Android's join transaction without exposing another member or listing
  the private roster. Parentless player reads remain denied. Room metadata
  (including Admin-added battle metadata) is consequently not a secret; a material
  ID does not authorize downloading the private material.

### Friends

- Request IDs are **`fromUid_toUid`**, matching Android. Exact fields:
  `fromUid`, `fromUsername`, `toUid`, `toUsername`, `status`, `createdAt`.
  Both profiles must exist and be non-guest, both names are profile-bound,
  participants differ, and the sender must have a non-anonymous token. Creation
  status is `pending`, with a server timestamp and no existing friendship edges.
- Only a non-guest recipient may change **only** `status` from `pending` to
  `declined` or `accepted`. Shape/profile bindings are checked again on update,
  so malformed legacy requests cannot be accepted or silently retained.
- Acceptance must atomically create both exact `{uid: otherUid}` edges and change
  the request status. Edge creation checks the **pre-write pending -> post-write
  accepted transition**, not merely an accepted post-write document. Previously
  accepted requests cannot replay after unfriend.
- Either participant can delete both edges in one batch. One-sided removal,
  outsider removal and edge updates are denied. Old request documents may be
  deleted by either participant. Re-adding requires a fresh pending request and
  fresh recipient acceptance. An already pending reciprocal request can be
  accepted freshly after removal; it is not authorization to replay acceptance.
- Keep the canonical ID convention aligned across clients. Underscore-delimited
  custom Firebase UIDs can produce ambiguous concatenated IDs; built-in Firebase
  generated UIDs are the expected Android identifiers. Identity freezing prevents
  overwriting another pair's request, but no arbitrary custom-UID migration is
  provided here.

### Private Storage and backend writes

- Android has no Storage SDK dependency/call sites. **All client Storage access
  is denied** at every path, including owners, guests, room members, unauthenticated
  users and paths named `public/`. There is no client sharing exception. Tests
  exercise bytes, metadata, download URL acquisition, list, upload, token metadata
  changes and deletion, including `backend/materials/{id}/original` and
  `parsed.json`, which are the backend's actual paths.
- Originals/parsed material are stored and served by the backend using Admin/IAM
  credentials and authenticated material endpoints. Security rules do not constrain
  Admin/IAM operations. Backend authorization, bucket IAM/ACLs, already issued
  bearer download tokens and signed URLs need separate controls; the rules do not
  revoke preexisting public/bearer links. The backend should not issue such links
  for private study material. Tests verify rules access, not production bucket IAM.
- Admin-style writes in tests use `withSecurityRulesDisabled`, then verify what a
  real authenticated or unauthenticated SDK client can read/mutate. This is a
  rules boundary test, not an integration test of the Python backend itself.

## Indexes and deployment configuration

`firestore.indexes.json` exempts private backend documents, history segments and
large battle maps from indexing. It adds `rooms(status,battleDeadlineAtMs)` for
the maintenance CLI's overdue-battle query. Android queries use public-room
equality, recipient equality, sender+recipient equality (index merging), and
single-field timestamp ordering. Emulator tests do not validate production index
availability; deploy the manifest and wait for the index to become ready.

`firebase.json` points deployment at both rules files and the index manifest.
`.firebaserc.example` is only a placeholder; tests explicitly choose the demo
project regardless of a developer's local Firebase project alias. No deployment
or commit is performed by these scripts.

## What is exercised

Positive client flows run next to adversarial attempts: zero-initialized profile
creation for password/Google/anonymous providers, linked guest updates preserving
trusted progression, username atomicity, authoritative history reads, room create/
join/leave/host transfer/final deletion, a simultaneous race for the last room
slot, real read-then-write friend acceptance, symmetric removal and fresh re-add.
Negative cases cover progression/session forgery, extra/missing/ill-typed fields,
rank/username spoofing, count-only/orphan/over-capacity writes, host hijack, all
mid-battle membership writes, request impersonation, malformed legacy requests,
old acceptance replay, private/backend collection reads and material sharing.
