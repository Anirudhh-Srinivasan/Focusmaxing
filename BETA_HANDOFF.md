# V1 Beta handoff

Work branch: **`feat/v1-beta-hardening`**. No push, deployment, PR publication or
release distribution has been performed. This is a **locally verified candidate**,
not an assertion that the full production/device definition of done has been met.

## Completed engineering

- Server-authoritative session clocks, validated Groq checkpoint receipts,
  idempotent transactional history/XP/streak/rank and zero-sum ranked RP.
- Requested 50/30/20 DawgScore, preserving existing XP formula and XP thresholds.
- Private durable Firebase Storage material, frozen identical ranked originals,
  host/member eligibility, deadline/forfeit settlement and private maintenance CLI.
- Android auth/onboarding/guest upgrade, loading/errors, solo lifecycle/retry and
  per-account local data, explicit pause/resume, ranked study/result navigation,
  friends/profile/friends leaderboard, lost-server-session abandonment recovery.
- Restrictive Firestore/Storage rules, index exemptions, actual emulator tests.
- Bounded body/file/parser/provider work, shared rate quota, revoked-token checks,
  safe logs/errors, production guards, health/readiness, nonroot Dockerfile.
- SHA-pinned CI/manual signed packaging, Gradle checksum/API-36-compatible AGP,
  environment templates and synchronized architecture/deployment/contribution docs.

Three existing UI edits are preserved and intentionally left unstaged: HomeScreen,
PixelComponents, and the owner's horizontal-scroll/reader-weight changes in
SoloStudyScreen. The shared SoloStudyScreen contains additional beta changes that
are staged separately. Do not discard the remaining owner diff after review.

The committed candidate was also verified in a separate clean detached worktree
at `c7aba33`, with **no local.properties, Firebase file or owner UI diff**: all 134
Python tests, 39 Android tests, debug APK/lint, demo tests/APK, 146 emulator rules
tests, clean npm install/audit gate, workflow lint and repository checks passed.
This rules out dependence on the owner's uncommitted files for compilation/tests.
Review and commit the preserved layout fixes separately before device acceptance.

## Actual verification

| Check | Result / boundary |
| --- | --- |
| Backend `python -m pytest -q` | **134 passed**, no failures/skips |
| Ruff check + format | Passed (backend and repository checker) |
| Python dependency consistency / audit | `pip check` clean; `pip_audit` no known advisories |
| Real TCP/uvicorn/parser smoke | Passed; intentional 401/409/503 when auth/profile/grader absent |
| Android `:app:testDebugUnitTest` | **39 passed**, including explicit demo mode rerun |
| Android `:app:assembleDebug` | **Passed**, normal and explicit demo configuration |
| Android `:app:lintDebug` | **0 errors, 21 warnings**; no baseline/suppression |
| Firestore/Storage rules | **146 passed / 5 suites**, 0 failed/skipped/cancelled |
| Real Google SDK persistence emulator smoke | Passed: shared byte hashes, both sessions, receipts, replays, concurrent settlement |
| npm high-severity audit | Exit 0: **0 high/critical; 14 moderate transitive dev-tool findings remain** |
| GitHub workflows | `actionlint 1.7.7` + ShellCheck passed locally; hosted execution **not run** |
| Repository JSON/action SHA/wrapper/artifact/secret-pattern checks | Passed; basic secret-pattern scan is not a security certification |
| Release guard, HTTP URL | Expected rejection, not a release build pass |
| Release guard, HTTPS placeholder without Firebase file | Expected rejection; no fake Firebase configuration supplied |
| Positive release build / signing | **Blocked by real Firebase/HTTPS/signing inputs**; no private signing credentials created |
| Docker image build/run | **Not run: Docker engine unavailable here**; CI includes the check |
| Live Groq/Firebase/Google and physical-device E2E | **Not run: external setup/device required** |

Commands and historical first-pass evidence: `backend/VERIFICATION.md`,
`app/ANDROID_BETA.md`, `security-tests/README.md`. There are **319 passing automated
tests across the three suites**, plus the separate HTTP and persistence smokes.
Mocked paid-provider tests validate SDK serialization/validation/errors, not live
grading quality/model availability. Storage emulator object APIs work; its
bucket-metadata probe is unsupported, so production `/ready` correctly stays 503
there. A successful memory-store health check is not a production dependency check.

## Exact local verification commands

Set your normal JDK/SDK environment (`JAVA_HOME`, Java 21 on PATH, `ANDROID_HOME` or
ignored `sdk.dir`). From the repository root:

```bash
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug --console=plain
./gradlew :app:testDebugUnitTest :app:assembleDebug -PFOCUSMAXXING_DEMO_MODE=true --console=plain
python scripts/check_repository.py
git diff --check
```

From `backend/`:

```bash
python3.11 -m venv .venv
.venv/bin/python -m pip install --upgrade pip==26.3 setuptools==84.2.1
.venv/bin/python -m pip install -r requirements-dev.txt
.venv/bin/python -m pytest -q
.venv/bin/python -m ruff check . ../scripts
.venv/bin/python -m ruff format --check . ../scripts
.venv/bin/python -m pip check
.venv/bin/python -m pip_audit
.venv/bin/python tests/smoke_http.py
.venv/bin/python maintenance.py --help
```

From `security-tests/` (Java 21 must be on PATH):

```bash
npm ci --ignore-scripts --no-audit --no-fund
npm audit --audit-level=high --omit=optional
npm test
./node_modules/.bin/firebase emulators:exec --config ../firebase.json --project demo-focusmaxxing-security --only firestore,storage "PYTHONPATH=../backend ../backend/.venv/bin/python ../backend/tests/emulator_smoke.py"
```

For release/deployment commands and all protected workflow secret names, follow
**DEPLOYMENT.md in order**. It intentionally separates local checks from external
mutations. Do not paste passwords/tokens into Git, chat, terminal command arguments
or Android source. README contains local development backend launch instructions.

## Owner-supplied external configuration

1. Firebase project/Firestore/actual private Storage bucket; enable Auth providers;
   Android `google-services.json`, OAuth web client and debug/release/Play certificate
   SHA fingerprints. Review legacy schema and untrusted client-awarded progression.
2. Backend Admin ADC/workload identity or secret service-account JSON/file with
   scoped Firestore/Storage/Auth permissions. Deploy the new rules/indexes first.
3. Groq account/key and a supported model. Verify a real selected-range grade and
   failed/revoked credential behavior; no live result is fabricated here.
4. HTTPS backend hosting, quotas/budget/alerts, readiness probes and private scheduler
   for `maintenance.py --apply`. Create a staging project/service before production.
5. Existing release keystore/alias/passwords and beta distribution account. Protect
   GitHub environment `beta`, supply documented variables/secrets, approve packaging.
6. Privacy/consent/retention/account-erasure requirements for uploaded material and
   external AI processing. The repository does not yet implement account erasure or
   policy-driven blob deletion/reconciliation.

## Physical-device acceptance checklist

Use the **exact signed beta candidate**, not just a debug/demo APK. Record device,
Android version, app version, backend commit/config and result for each check.

### Accounts
- [ ] Fresh install shows real configuration/auth, never silent simulated grading.
- [ ] Register/sign in email, invalid email/password and existing-email errors.
- [ ] Google account picker, cancellation, no-account state and valid token exchange.
- [ ] Two accounts racing for one username: one succeeds, other gets useful error.
- [ ] Guest onboarding, study/history, link email/Google without losing UID/progress.
- [ ] Linked credential succeeds but profile update loses network; retry reconciles.
- [ ] Sign-out/in, app restart and account switch do not reveal another user's files,
      active checkpoint answers, friends or history. Revoked token fails safely.

### Solo / reader
- [ ] Import UTF-8 TXT and text-based PDF, start page and all production durations.
- [ ] Unsupported/oversize/empty/scanned/encrypted/corrupt files show clear errors.
- [ ] PDF scrolling/zoom/retry and long-page rendering on low-memory devices.
- [ ] Reader pause/resume, rotation, home button, lock/unlock, app switch and kill.
- [ ] Background timer pauses; failed pause clearly remains pending until reconciled.
- [ ] Checkpoint timer stops, 15–150-word/2–4-sentence validation and no-content path.
- [ ] Drop network during grade/after accepted response; retry does not regrade,
      duplicate a segment, award XP twice or lose the saved answer.
- [ ] Lose finish response/restart; final history/XP/streak/rank remain exactly once.
- [ ] Fresh install/erased local state with server active session: explicit recovery
      confirms abandonment, retains graded work, permits a new session.
- [ ] Score components, raw/capped XP, result/run-it-back and history match Firestore.
- [ ] Font scaling, TalkBack, touch targets, dark contrast, narrow/landscape screens,
      keyboard and system insets; deny notification permission without breaking study.

### Multiplayer / social
- [ ] Public/private room creation/code lookup, collision retry and nonexistent code.
- [ ] Race for last capacity slot; no fourth member, phantom count or orphan player.
- [ ] Nonhost leave, host handoff, last-host deletion and join/leave/start races.
- [ ] Guest member blocks ranked start; host-only start; freeze prevents later join.
- [ ] Every member reads the **same file bytes/pages**, topic/duration/start page.
- [ ] Two- and three-device matches: checkpoints, reconnect, simultaneous finish and
      replay, RP conservation, signed deltas, ties and no duplicate battlesPlayed.
- [ ] Host disconnect after start does not remove other members' material access.
- [ ] Finish/forfeit, never-started/late member, expired deadline, explicit settlement
      and private scheduled settlement produce consistent outcomes.
- [ ] Send/accept/decline requests, duplicate send, remove/re-add, empty/error states,
      read-only profiles and friends leaderboard deterministic tie order.
- [ ] Direct forged XP/RP/history/material/room/friend writes are denied in staging.

## Priorities after review

**P0:** complete configuration + live smoke, verify hosted CI/Docker, supply signing
and pass this device checklist, approve the documented RP/consistency policy, and
resolve privacy/legacy-data decisions before inviting testers.

**P1 (genuine remaining code/operations):** retention/account-erasure/orphan cleanup,
private scheduler provisioning/monitoring, upstream moderate CLI dependency fixes,
load/cost and live multi-replica tests, reproducible transitive/image digest locks,
remaining lint notices. Positive release/config validation is not yet evidenced.

**P2 (optional product expansion):** cross-device reader reconstruction, global
leaderboard/RP tiers, OCR and stronger abuse checks. No cheat-proof claim: server
ownership prevents forged numbers, not proving human effort or original recall.

The test counts above are not substitutes for these open gates. Review
V1_ROADMAP.md for the continuously maintained acceptance status.
