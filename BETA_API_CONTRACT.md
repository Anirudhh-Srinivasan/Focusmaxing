# Beta integration contract

This is the implementation contract between Android and FastAPI. All non-health
endpoints require Firebase ID tokens; development auth is explicit and local-only.
JSON uses existing Android camelCase names. Firestore remains the single progression
source of truth. Clients never submit trusted scores, XP, RP, dates or elapsed time.

## Solo

- Existing `POST /materials` multipart `file`, `topic` => materialId/pageCount/pageWordCounts.
- `POST /sessions/start` JSON `{sessionId, materialId, materialName, topic,
  durationSeconds, startPage, localMaterialId}` => `{sessionId, startedAtMs}`.
  sessionId is a client UUID and start is idempotent. Production durations: 1500,
  2700, 3600, 5400 seconds; 120 seconds only in explicit development mode.
- `POST /sessions/{sessionId}/pause` and `/resume` with no body => session state.
  Pause includes checkpoint time; server calculates active time and interruptions.
- Extend `POST /checkpoint/score` with optional `sessionId`, `checkpointId`,
  `nothingCovered` (default false). Standard payload remains materialId/fromPage/
  toPage/summary. Session checkpoints require stable checkpointId, are idempotent,
  verify material association and return existing grade fields plus `segment`
  (a complete existing SoloSegmentRecord object). No-content summaries are allowed
  only for nothingCovered=true. Session pause is maintained until explicit resume.
- `POST /sessions/{sessionId}/finish` JSON `{abandoned: boolean}` => complete
  existing SoloSessionRecord JSON, recomputed by backend, persisted with profile in
  one idempotent Firestore transaction. Never trust submitted segment records.
- Additive `GET /sessions/active` => `{session: null | {sessionId, topic, roomCode,
  startedAtMs, status, activeSeconds, interruptions, pausedAtMs}}`; owner-only
  discovery for explicit lost-state abandonment. This snapshot does not advance
  the running clock. Finished history includes nullable roomCode persistently.
- Finish adds scalar `dawgScore`, `completionScore`, `recallScore`, `consistencyScore`.
- Additive `POST /rooms/{code}/settle` takes no body and returns room outcome state.

## Ranked rooms

Existing Firestore room create/join/leave and listeners remain, protected by rules.
Backend privileged battle transition: `POST /rooms/{code}/start` with JSON
`{materialId, topic, durationSeconds, startPage}`. Verify host, waiting state,
2–3 non-guest members; atomically freeze `battleMemberIds`, immutable material and
duration, set status `studying`. Return room metadata. Room data contains
`battleMaterialId`, `battleTopic`, `battleDurationSeconds`, `battleStartPage`.
`GET /rooms/{code}/material` returns shared original PDF/TXT only to frozen members.
`POST /rooms/{code}/sessions` JSON `{sessionId, localMaterialId, materialName}`
starts/returns that member's authoritative session using frozen room settings.
Session finish settles ranked outcome only after all frozen members finish or
forfeit; rank thresholds remain existing XP tiers. No invented RP tiers. Use a
documented zero-sum pairwise score difference RP formula if implementing RP, with
idempotent settlement and no client write paths. No secrets or fake production data.

## Scoring policy

Preserve existing word-credit/recall XP policy and XP tiers as legacy point policy.
Add deterministic DawgScore (0–100): 0.5 × completion percent (server active time /
committed duration), 0.3 × server-graded recall, 0.2 × consistency (server-observed
pause/interruption policy). Expose score breakdown. Explicitly document any policy
introduced where no product decision existed. Honest caveat: no client/server app
can prove a person is studying; server ownership prevents forged numbers, not all
behavioral cheating.
