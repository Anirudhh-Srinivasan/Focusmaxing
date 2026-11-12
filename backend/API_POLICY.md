# V1 beta API and scoring policy

This supplements the root shared contract; all public JSON uses camelCase. No
client score, elapsed time, date, XP, RP, segment or completion record is accepted.
Unknown JSON request fields and coercible wrong types are rejected with 422.

## Exact integration shapes

| Endpoint | Request | Response |
|---|---|---|
| `POST /materials` | multipart: exactly one `file` and one `topic` | `{materialId,pageCount,pageWordCounts}` |
| `POST /sessions/start` | `{sessionId,materialId,materialName,topic,durationSeconds,startPage,localMaterialId}` | `{sessionId,startedAtMs}` |
| `GET /sessions/active` | no body | `{session:null}` or owner-only summary (`sessionId,topic,roomCode` and clock state) |
| `POST /sessions/{sessionId}/pause` | no body | `{sessionId,startedAtMs,status,activeSeconds,interruptions,pausedAtMs}` |
| `POST /sessions/{sessionId}/resume` | no body | same state shape |
| `POST /checkpoint/score` | `{materialId,fromPage,toPage,summary,sessionId?,checkpointId?,nothingCovered?}` | `{recallScore,wordsCovered,feedback,keyPointsMissed,pagesReflected,segment?}` |
| `POST /sessions/{sessionId}/finish` | `{abandoned:boolean}` | complete SoloSessionRecord, plus additive score fields below |
| `POST /rooms/{code}/start` | `{materialId,topic,durationSeconds,startPage}` | frozen room metadata |
| `GET /rooms/{code}/material` | no body | original PDF/TXT bytes, attachment; frozen members only |
| `POST /rooms/{code}/sessions` | `{sessionId,localMaterialId,materialName}` | `{sessionId,startedAtMs}` |
| `POST /rooms/{code}/settle` | no body | room metadata; expired missing members forfeit atomically |
| `GET /health`, `GET /ready` | public | `{status:"ok"}` / `{status:"ready"}` |

All but health/readiness require Firebase Bearer ID tokens. Development mode needs
an explicit `X-Dev-User` (no default user) and a loopback peer. Token scheme is
case-insensitive; raw tokens/Basic auth/dev headers in production do not work.
Admin verifies revocation and disabled accounts on every authenticated request.

`sessionId` must be a UUID; `checkpointId` is a stable opaque 1–128 character ID
containing letters, digits, underscore or hyphen. Checkpoint/session material IDs
and local material IDs use that same bounded character set. Room codes are six
uppercase letters/digits. Production duration choices: 1500/2700/3600/5400 seconds;
120 is available only with explicit APP_ENV=development/test.

`segment` has exactly these existing Kotlin fields:

```text
fromPage, toPage, pagesCovered, wordsCovered, activeSeconds, recallScore,
paceWpm, interruptions, points, pagesReflected, pageWordCounts, cappedWords,
recallFactor, focusFactor, feedback, keyPointsMissed, didNotCoverAnything
```

Finished records have all existing SoloSessionRecord fields:

```text
sessionId, topic, materialId, materialName, startedAtMs, endedAtMs,
durationSeconds, activeSeconds, startPage, lastPageReached, segments,
totalWordsCovered, interruptions, rawPoints, totalPoints, counted, abandoned,
dateKey, xpAfter, rankAfter
```

**History `materialId` is the supplied `localMaterialId`**, preserving Kotlin's
run-it-back/local file lookup. The backend upload ID remains private authoritative
state. `lastPageReached` comes from accepted checkpoint ranges, not reader claims.
`pageWordCounts` is the full material list, as in existing Kotlin.

Finished history also includes nullable `roomCode`, for persistent ranked outcome
lookup on another device. `GET /sessions/active` is discovery-only and does not
advance time; explicit abandon/finish clears the active slot after local data loss.

Four optional/additive finish fields are scalar numbers: `dawgScore`,
`completionScore`, `recallScore`, `consistencyScore` (0–100). Kotlin clients can add
defaulted fields or ignore unknown keys. There is no nested scoreBreakdown DTO.
Room metadata contains `code,status,hostId,battleMemberIds,battleMaterialId,
battleTopic,battleDurationSeconds,battleStartPage,battleStartedAtMs,
battleDeadlineAtMs,battleResults` and, on settlement,
`battleRpDeltas,battleSettledAtMs`. A result entry is
`{sessionId:string|null,dawgScore:number,abandoned:boolean}` keyed by UID.

## Authoritative timing and replay

- Server timestamps use UTC milliseconds. Active time advances only while running,
  excludes every pause, is clamped to the commitment, and cannot go backwards.
  Server clocks across workers must be synchronized.
- One unfinished session per UID (solo or ranked) prevents overlapping time
  farming. Sessions expire for live transitions after 24 wall-clock hours; abandon
  to clear the active pointer. Finish with `abandoned=false` requires the committed
  active duration, not just wall time. `abandoned=true` preserves legitimately
  completed checkpoint XP under the legacy minimum-time/daily-cap policy.
- Start replays return the original timestamp. A changed start request with the
  same UUID is 409. A finished start replay also returns its original timestamp.
- Checkpoints auto-pause if necessary; an explicit prior `/pause` is supported.
  They remain paused until `/resume`. There is one accepted checkpoint per pause
  generation, and positive new active time is required. No-content checkpoints
  allow an empty/missing summary only when `nothingCovered=true`; no Groq call.
- A transaction reserves a checkpoint with a 120-second lease before grading.
  The same request hash replays its saved response (even after finish); a changed
  request with the same ID is 409. Concurrent work/resume/finish during a live lease
  returns 409. Crashed workers can be retried with the original ID after lease
  expiry; an expired pending checkpoint can also be abandoned. A normal provider
  failure releases its reservation and leaves the session paused.
- Groq calls happen outside transaction retries. Lease replacement can cause a
  duplicate provider charge after a crashed/very slow worker, but only one receipt
  can commit. Provider calls are not exactly-once; progression is idempotent.
- Finish atomically saves `users/{uid}/sessions/{sessionId}`, the user's progression,
  the private terminal session and the active pointer. Any finish replay returns
  that immutable record, regardless of its new abandoned flag; never re-awards XP.
- A maximum of 32 checkpoints bounds Firestore document size. Page word credit
  cannot repeat within a session. Ranges may overlap for review, but already
  credited reflected pages earn no more word-credit XP.

## Legacy XP (preserved)

1. Credit only words on unique, server-graded reflected pages in the chosen range.
   Standalone legacy `/checkpoint/score` retains its selected-range `wordsCovered`
   response; session-backed responses use actual credited words.
2. `cappedWords = floor(min(creditedWords, activeSeconds / 60 * 400))`.
3. `recallFactor = 0` below 45 recall; otherwise `recallScore / 100`.
4. `focusFactor = max(0.5, 1 - 0.05 * segmentInterruptions)`.
5. `points = roundTiesToEven(cappedWords * recallFactor * focusFactor / 50)`.
6. Sessions count after 600 active seconds (60 in explicit development/test), with
   at most 600 XP per UID per UTC finish date. Segment points in finished records
   are truncated sequentially to the remaining daily allowance; rawPoints retains
   the pre-cap sum. Counted sessions update sessionsPlayed/streak even at zero XP,
   matching Kotlin accounting. Same-day streak stays; consecutive days add one;
   any other gap resets to one. Uncounted sessions leave those counters unchanged.
7. `dawgRank` is derived from XP only: Bronze 0, Silver 1000, Gold 2500,
   Platinum 5000, Diamond 9000, Master 15000, Grandmaster 25000.

## New explicit product policies

These choices fill gaps in the shared contract, rather than claiming a prior RP
or server-observed consistency policy existed:

- **Interruptions:** each distinct server-observed pause of at least 30 seconds
  contributes one interruption, once. Repeated pause calls do not reset its clock
  or add counts. This includes checkpoint/grading time, because the no-body pause
  contract provides no trusted reason to distinguish a checkpoint from an absence.
  An interruption observed after a checkpoint belongs to the next segment's XP
  accounting (or session total if there is no next segment). No background/lifecycle
  event is inferred unless the client calls pause. The Android UI should call it.
- **DawgScore:** completion = `100 * serverActiveSeconds / committedSeconds`;
  recall = `sum(segmentRecall * segmentActiveSeconds) / max(1, sessionActiveSeconds)`;
  ungraded time contributes zero recall. Consistency = `max(0,100-5*interruptions)`.
  DawgScore = `0.50*completion + 0.30*recall + 0.20*consistency`, rounded to two
  decimals. This is independent from legacy XP; no XP multipliers/ranks are changed.
  Even an empty short session may have a consistency component; it earns no XP.
- **Ranked RP:** use finished DawgScore, but every forfeit/abandonment scores zero
  for the battle. For each unordered pair `(A,B)`, transfer
  `roundTiesToEven((scoreA-scoreB)/10)` RP from B to A. Sum transfers per member.
  Examples: 100 vs 0 => +10/-10; 90/50/10 => +12/0/-12; ties => zero.
  Two players can transfer at most 10 per player; three at most 20. RP is signed
  and may become negative: flooring at zero would break conservation. No RP tiers.
- **Ranked timeline:** host transaction freezes 2–3 non-guest profile UIDs and one
  host-owned material. Members start their own active timers from server acceptance,
  using immutable room settings. This is not a synchronized countdown. The wall
  deadline is host start + commitment + 30 minutes of pause/join grace. Starting too
  late to complete is rejected. Late finishes become forfeits. The last finish or
  a frozen member's `/settle` after the deadline forfeits absent members and updates
   every member's RP/battlesPlayed plus room outcome in one transaction. The tested
   `maintenance.py` CLI can settle overdue rooms in bounded batches; it is dry-run
   unless `--apply`. An owner-provisioned private scheduler must invoke it if
   settlement should occur without member traffic. No scheduler is deployed here.

## Error/limit compatibility notes

- No required contract fields were renamed. `/rooms/{code}/settle` and the two
  public health endpoints are additive. Strict UUID/ID/type validation, one active
  session, positive-time checkpoints, no-body transitions and incomplete-finish
  rejection are deliberate tightening of previously unspecified behavior.
- Error envelope is `{"detail": string | {"code": string,"message": string}}`.
  Invalid JSON/model fields use generic `invalid_request` without echoing input.
  HTTP: 401 invalid auth, 403 unauthorized action, 404 inaccessible resource,
  409 state/idempotency conflict, 413 size, 422 validation, 429 quota,
  502 invalid/provider failure, 503 dependencies/busy, 504 provider timeout.
- JSON bodies <=16 KiB; upload bodies <=20 MiB+64 KiB multipart overhead and files
  <=20 MiB. Exactly one file/topic, topic <=120 chars, names <=255, 300 pages max
  for PDF and TXT, <=2 million extracted characters, 60 pages per checkpoint,
  summaries 15–150 words and <=5000 chars. Server does not require 2–4 sentences;
  Android can retain its stricter UX validation. Empty recall only for no-content.
- Per UID: 30 authenticated requests per aligned 60-second window, shared in
  Firestore across workers (fixed windows can burst at the boundary). Four uploads,
  two parser children, four provider calls per worker; launcher caps concurrent
  HTTP connections at 64 per worker. Parser: 15-second wall/10-second CPU timeout,
  512 MiB address space, 32 file descriptors; no inherited secrets; no OCR, no remote
  URLs, encrypted/image-only/invalid PDFs rejected. Body reception deadline 30 sec.

Server ownership prevents forged progression numbers, not proof of actual study.
Clients can omit pauses or summarize copied content; language-model grades are
not deterministic across model changes. Never advertise this as cheat-proof.
