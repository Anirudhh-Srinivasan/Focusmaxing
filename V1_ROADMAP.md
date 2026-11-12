# V1 Beta engineering status

Last updated: 2026-11-13. Work branch: `feat/v1-beta-hardening`.

Status: **implemented, locally verified beta candidate; not yet approved for real
tester distribution**. External configuration/device and operational gates below
remain explicit. No deployment, push, or published release is claimed.

## Acceptance gates

- [x] Account/onboarding/guest upgrade/restoration code and automated auth-state tests.
- [x] Solo PDF/TXT objective/timer/pause/checkpoint/results/history integration and lifecycle/retry tests.
- [x] Backend owns grading, timing, scoring and idempotent Firestore progression.
- [x] Capacity/membership/host rules and identical ranked original verified on emulators.
- [x] Ranked start/study/results/RP code integrated; backend persistence/replay tests pass.
- [x] Friends/profile/friends-XP leaderboard and authorization/failure-state implementation.
- [x] Firestore/Storage emulator allow/deny tests: 146 passed.
- [x] Python: 134 passed, Ruff/pip check/audit and TCP smoke pass.
- [x] Android: 39 unit tests pass; debug APK builds; lint 0 errors / 21 warnings.
- [x] CI/deployment/signing/manual beta packaging and exact owner handoff documented.
- [ ] Live Firebase/Groq/Google provider and signed-release end-to-end acceptance.
- [ ] Two/three physical-device ranked matches, accessibility and lifecycle acceptance.
- [ ] Hosted CI (including Docker build/run) green after owner pushes reviewed branch.
- [ ] Privacy/retention/account-erasure operations and real environment load/cost review.

## Inspection baseline

Existing architecture: Compose/MVVM/repositories, Firebase Auth and Firestore,
FastAPI/pypdf/Groq. No tracked Firebase Storage rules, CI or Docker configuration.
Existing solo scoring uses word-credit × recall × interruption factor, **not** the
requested 50% completion / 30% recall / 20% consistency DawgScore. Existing XP rank
thresholds are 0, 1,000, 2,500, 5,000, 9,000, 15,000 and 25,000; preserve these.
There is no established RP award formula in the inspected code.

Critical baseline findings: client-authoritative XP/session writes; rules permit
self-awarded progression; rooms have no battle-start flow; Groq calls lack explicit
timeouts; no health endpoint; development fakes activate automatically.

Three pre-existing uncommitted UI changes in HomeScreen.kt, SoloStudyScreen.kt and
PixelComponents.kt belong to the owner and must not be discarded or committed as
our changes.

## Owner-only configuration and validation

- Firebase project, enabled Auth providers, Android config, Google OAuth client/SHA.
- Firebase Admin service account or workload identity, Firestore/Storage setup.
- Groq account/key; live grading smoke test (no credentials assumed).
- Production HTTPS host, signing keystore, beta distribution account.
- Physical-device lifecycle, accessibility, notification, Google login and multiplayer QA.

## Work log

- Inspected tracked source inventory, current diff, backend, repositories, scoring,
  models and room/auth flows. Created dedicated feature branch.
- Baseline environment lacked Java on PATH. Java tooling became available during
  isolated work; builds use existing JDK 21 and Android SDK, emulator CLI now needs
  Java 21 on PATH. No owner machine global configuration was modified.
- Backend work replaced client authority with Firestore transactions, private durable
  Storage, bounded parser/Groq requests, revoked-token verification, structured logs,
  shared UID quotas, health/readiness and idempotent ranked settlement.
- Android work added real lifecycle/checkpoint/finish commands, ranked frozen-material
  flow, per-account persistence, guest-link token refresh, explicit demo/fail-closed
  config and optional existing-keystore release signing.
- Rules hardened with emulator-positive/adversarial coverage. Integration caught and
  fixed private room self-membership probes; index exemptions protect large documents.
- Integration review added lost-UUID abandonment recovery and permanent roomCode
  history, bounded PDF bitmaps without recycling displayed images, no-Google-account
  messages, AGP 8.10.1/API 36 support and the Gradle distribution checksum.
- Real SDK emulator smoke verifies identical original hashes, both members' sessions,
  checkpoint/finish replays and concurrent settlement. Auth/paid grading are injected
  only in that test, not production. Emulator bucket metadata probe remains unsupported.
- Added private maintenance CLI (dry-run default) for scheduler-driven overdue battles.
- Dependency review replaced vulnerable Firebase CLI 14.22.0 with 15.36.0 and a tested
  grpc patch override: 0 high/critical npm findings; 14 moderate dev-tool findings remain.
- Added SHA-pinned Actions quality gates/manual signed packaging and portable docs.
- Repeated the committed candidate's checks in a clean detached worktree without
  local.properties/Firebase config/the owner's UI diff: 134 Python tests, 39 Android
  tests and APK/lint/demo builds, 146 emulator rules tests, clean npm install/audit
  gate, workflow lint and repository checks passed. The original three-file UI
  diff remains exactly preserved for separate owner review/commit.

## Prioritized remaining work

### P0 — before testers

1. Owner provisions Firebase/Storage/Auth/OAuth/Groq/HTTPS and reviews legacy data.
2. Deploy reviewed rules/indexes/backend, verify real IAM/revocation/Groq responses,
   restart persistence and abuse/cost limits. Do not trust old client-awarded stats.
3. Owner supplies existing signing credentials, completes positive release/signature
   validation and protected beta packaging. No unsigned/demo public distribution.
4. Run BETA_HANDOFF.md physical-device checklist, especially lost responses, process
   kill/background pause, Google linking, PDF reader and simultaneous ranked finishes.
5. Run hosted CI/Docker gates and establish privacy notice/consent/retention decisions.

### P1 — operational/code work still open

- Implement policy-approved retention/account-erasure and orphan reconciliation jobs;
  no safe retention duration/account deletion policy existed to apply blindly.
- Provision private periodic maintenance CLI scheduling; monitor settlement backlog.
- Resolve upstream moderate dev-tool advisories without incompatible forced downgrades.
- Load/cost/latency testing and live multi-replica validation; Python transitive hash
  lock and Docker digest pin; review remaining nonfatal Android lint/dependency notices.

### P2 — optional, not represented as completed V1 behavior

- Full cross-device reader reconstruction after app data loss (current explicit
  recovery ends and saves the stranded session).
- Global leaderboard, RP-based rank policy, OCR, password reset/email verification
  UI and stronger abuse/plagiarism controls, if product scope calls for them.
