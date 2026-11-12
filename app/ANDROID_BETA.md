# Android V1 beta integration

All production material, checkpoint, session and ranked requests use Firebase
Bearer ID tokens. There is no `X-Dev-User` fallback. `FirebaseSoloRepository`
reads Firestore history and delegates lifecycle/award operations to the backend;
it never writes progression. The only client profile initialization is the
rules-required zero-valued new-account profile.

## Build configuration

Values resolve in this order: Gradle project property (`-P...`), environment,
root `local.properties`. No credentials or Firebase configuration are generated.

| Name | Purpose |
| --- | --- |
| `FOCUSMAXXING_BACKEND_URL` | HTTPS service base URL; required for real builds. |
| `FOCUSMAXXING_GOOGLE_WEB_CLIENT_ID` | Google Credential Manager web client ID; email/guest auth remain available without it. |
| `FOCUSMAXXING_DEMO_MODE=true` | Explicit debug-only local accounts/simulated recall, with a visible demo indicator. Rejected when real Firebase resources are present. |
| `FOCUSMAXXING_DEVELOPMENT_MODE=true` | Debug-only 120-second sessions/fast checkpoints. Allows HTTP only to localhost, 127.0.0.1, ::1 or Android emulator 10.0.2.2. Real requests still require Firebase tokens. Backend must separately enable its development timing policy. |
| `FOCUSMAXXING_KEYSTORE_PATH` | Optional existing release keystore path (relative to root project or absolute). |
| `FOCUSMAXXING_KEYSTORE_PASSWORD` | Existing keystore password. |
| `FOCUSMAXXING_KEY_ALIAS` | Existing signing key alias. |
| `FOCUSMAXXING_KEY_PASSWORD` | Existing signing key password. |

Signing configuration is all-or-none. With all four unset, release output is
unsigned. Release ignores both debug mode flags and validates HTTPS plus an
`app/google-services.json` with the expected package, project ID, app ID and API
key. `:app:validateReleaseConfiguration` can check those inputs separately.
Missing runtime configuration displays a build-configuration error; it never
selects fake repositories or fake AI automatically.

## Integration details

- Start UUIDs and checkpoint UUIDs/answers are committed to account-scoped private
  preferences before network requests. Retries reuse the original intent.
  Accepted checkpoint receipts are saved before finishing; a lost finish response
  does not cause regrading or another appended segment.
- State and copied files are partitioned by authenticated UID. Legacy unowned
  preferences are intentionally not migrated. Account changes cancel operations
  and dispose account-specific viewmodels. Repositories survive Activity recreation.
- Pause, Activity backgrounding and process recovery stop the local reader timer.
  A failed pause remains pending, and server pause reconciliation precedes resume.
  Neither grading nor the segment-result screen automatically resumes study.
  Local timer estimates are re-anchored to returned server active seconds; XP and
  RP always come from server results.
- Hosts upload the original PDF/TXT, choose the topic/duration/start page, then
  request the privileged room start. Navigation follows the Firestore `studying`
  snapshot. Every frozen member, including the host, downloads that original and
  starts a member session with no client-supplied duration or trusted timing.
- Results consume backend scalar `dawgScore`, `completionScore`, `recallScore`,
  `consistencyScore`. RP/outcomes come from room `battleResults`, `battleRpDeltas`
  and `battleSettledAtMs`. XP tier thresholds and word-credit policy are preserved.
- Android uses the additive `POST /rooms/{code}/settle` documented in
  `backend/API_POLICY.md` for explicit ranked refresh/deadline settlement. This
  extends the root contract without changing its required endpoint shapes.
- Completed ranked session-to-room associations are stored per UID so recent-run
  results can reopen the room outcome after an app restart. Existing frozen members
  may reopen a studying/finished room by its code; new members cannot join it.
- Waiting-room back navigation performs leave/host handoff. Mid-battle departures
  use authoritative abandoned-session finish. Friend requests are retry-safe;
  accepting is transactional and removal deletes both edges in one batch.
  The leaderboard is explicitly the user's friends XP leaderboard, not a global
  ranking or a new RP tier system.

## Verification boundaries

Initial agent verification used the existing JDK at
`/home/anirudhh/.jdks/jbr-21.0.11` and Gradle cache at
`/home/anirudhh/.gradle`:

- `:app:testDebugUnitTest :app:lintDebug --console=plain`: **passed**, 34 tests;
  lint **0 errors, 16 warnings**, with no lint baseline/suppressions added.
- `:app:testDebugUnitTest -PFOCUSMAXXING_DEMO_MODE=true --console=plain`:
  **passed**, including explicit fast-mode scoring configuration.
- `git diff --check -- app`: **passed**.
- `:app:validateReleaseConfiguration`: expected rejection of the current HTTP URL.
- The same validation with `-PFOCUSMAXXING_BACKEND_URL=https://example.invalid`:
  expected rejection of absent `app/google-services.json`.

Commands used `JAVA_HOME` and `GRADLE_USER_HOME` set to those existing paths.
No Java/SDK install or owner setup was requested. Positive release/signing
validation was not possible without the real deployment configuration.

JUnit/coroutine tests cover auth ordering/retry/loading, fake identity and friend
flows, host handoff, lifecycle timing, account switches, durable checkpoint
intent/retry, authoritative finish receipts and exact backend payloads. Debug
compilation and Android lint are runnable without a production Firebase file.

A real Firebase/Groq deployment, Google provider configuration, multi-device
PDF/TXT battle, Android picker/rotation/background behavior and release signing
still require device/deployment smoke checks. No such live end-to-end run is
claimed by unit tests.

Integration review added authenticated `GET /sessions/active` and an explicit
setup-screen recovery confirmation to end a lost server session, retain graded
work, and free the account's active slot. This also supports fresh-device recovery
by abandoning, not reconstructing an absent private reader file. History records
now persist roomCode server-side instead of relying only on the local mapping.
The integration pass upgraded AGP to 8.10.1 for API 36, verified the Gradle wrapper
distribution checksum, bounded PDF bitmap allocation/cache, and added explicit
NoCredentialException messages. Updated final check counts are in BETA_HANDOFF.md.

A process kill or network outage can prevent timely server pause delivery; the
local UI shows pending reconciliation rather than claiming the server stopped. For a
frozen member who never started a session and is already past the start cutoff,
the backend rejects a new member session; deadline settlement is the available
forfeit path. Scores are estimates, not proof of actual studying.
