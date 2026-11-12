package com.topdawg.focusmaxxing.solo

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.topdawg.focusmaxxing.data.*
import com.topdawg.focusmaxxing.solo.ai.RecallAiService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.time.LocalDate
import java.util.UUID
import kotlin.random.Random

enum class SoloPhase { SETUP, COUNTDOWN, READER, PAUSED, CHECKPOINT, SEGMENT_RESULT, RESULTS }

data class SoloUiState(
    val phase: SoloPhase = SoloPhase.SETUP,
    val materials: List<SoloMaterial> = emptyList(),
    val selectedMaterial: SoloMaterial? = null,
    val activeSession: ActiveSoloSession? = null,
    val recentSessions: List<SoloSessionRecord> = emptyList(),
    val historyLoading: Boolean = true,
    val historyError: String? = null,
    val remainingSeconds: Long = 0,
    val loading: Boolean = false,
    val error: String? = null,
    val isFakeAi: Boolean = false,
    val lastSegment: SoloSegmentRecord? = null,
    val completedSession: SoloSessionRecord? = null,
    val rankedRoom: Room? = null
)

class SoloViewModel(
    private val appContext: Context?,
    private val auth: AuthRepository,
    private val repository: SoloRepository,
    private val localStore: StudyLocalStore,
    private val materialFiles: SoloMaterialFiles?,
    private val recallAi: RecallAiService,
    private val ranked: RankedBackend? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val roomRepository: RoomRepository? = null
) : ViewModel() {
    private val uid = localStore.uid
    val currentUserId get() = uid
    private val _uiState = MutableStateFlow(SoloUiState(isFakeAi = recallAi.isFake))
    val uiState = _uiState.asStateFlow()
    private var operation: Job? = null
    private var historyJob: Job? = null
    private var ticker: Job? = null
    private var rankedJob: Job? = null
    private var foreground = true
    private var pendingStart: ActiveSoloSession? = null
    fun currentState() = _uiState.value

    init {
        restore()
        observeHistory()
        viewModelScope.launch {
            auth.authChanges.collect { current ->
                if (current != uid) {
                    operation?.cancel(); historyJob?.cancel(); ticker?.cancel(); rankedJob?.cancel(); cancelAlarm()
                    pendingStart = null
                    _uiState.value = SoloUiState(historyLoading = false, isFakeAi = recallAi.isFake)
                }
            }
        }
    }

    private fun checkOwner() { check(auth.currentUserId == uid) { "Your account changed. Please reopen study." } }
    private fun restore() {
        if (auth.currentUserId != uid) return
        val materials = runCatching { localStore.materials() }.getOrDefault(emptyList())
        var active = runCatching { localStore.activeSession() }.getOrNull()
        // A process restart cannot establish uninterrupted foreground study. Reconcile a pause first.
        if (active != null && active.startConfirmed) {
            active = active.copy(pausedAtMs = active.pausedAtMs ?: now(), pausePending = true)
            localStore.saveActiveSession(active)
        }
        _uiState.value = _uiState.value.copy(materials = materials, selectedMaterial = materials.firstOrNull(), activeSession = active,
            phase = phaseFor(active), remainingSeconds = active?.let(::remaining) ?: 0, lastSegment = active?.completedSegments?.lastOrNull())
        active?.roomCode?.let(::observeRanked)
        if (active != null) startTicker()
    }

    fun openSolo() {
        checkOwner()
        val active = localStore.activeSession()
        _uiState.value = _uiState.value.copy(phase = phaseFor(active), activeSession = active,
            materials = localStore.materials(), selectedMaterial = localStore.materials().firstOrNull(), error = null)
        if (active?.pausePending == true) reconcilePause()
    }

    private fun phaseFor(active: ActiveSoloSession?) = when {
        active == null -> SoloPhase.SETUP
        active.isAbandoned -> SoloPhase.PAUSED
        !active.startConfirmed -> SoloPhase.PAUSED
        active.checkpointSubmitted && !active.checkpointIsFinal -> SoloPhase.SEGMENT_RESULT
        active.checkpointActiveElapsedMs != null -> SoloPhase.CHECKPOINT
        active.pausedAtMs != null -> SoloPhase.PAUSED
        else -> SoloPhase.READER
    }

    fun retryHistory() = observeHistory()
    fun finishUnfinishedServerSession() = action {
        require(localStore.activeSession() == null) { "Resume or leave the local session first." }
        val saved = repository.abandonUnfinishedServerSession(uid)
        checkOwner()
        if (saved == null) reportError("No unfinished server session was found for this account.")
        else {
            saved.roomCode?.let { localStore.rememberRoomSession(saved.sessionId, it); observeRanked(it) }
            _uiState.value = _uiState.value.copy(phase = SoloPhase.RESULTS, completedSession = saved, rankedRoom = null)
        }
    }
    private fun observeHistory() {
        historyJob?.cancel()
        historyJob = viewModelScope.launch {
            try {
                checkOwner()
                _uiState.value = _uiState.value.copy(historyLoading = true, historyError = null)
                repository.observeRecentSessions(uid).collect { raw ->
                    checkOwner()
                    val records = raw.map { it.copy(roomCode = it.roomCode ?: localStore.roomForSession(it.sessionId)) }
                    val completed = _uiState.value.completedSession
                    _uiState.value = _uiState.value.copy(recentSessions = records, historyLoading = false,
                        completedSession = records.firstOrNull { it.sessionId == completed?.sessionId }?.copy(roomCode = completed?.roomCode) ?: completed)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _uiState.value = _uiState.value.copy(historyLoading = false, historyError = e.message ?: "Could not load recent sessions.") }
        }
    }

    private fun action(block: suspend () -> Unit) {
        if (operation?.isActive == true) return
        _uiState.value = _uiState.value.copy(loading = true, error = null)
        operation = viewModelScope.launch {
            try { checkOwner(); block(); checkOwner(); _uiState.value = _uiState.value.copy(loading = false) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (auth.currentUserId == uid) {
                if (localStore.activeSession()?.startConfirmed == false) _uiState.value = _uiState.value.copy(phase = SoloPhase.PAUSED)
                reportError(e.message ?: "Request failed. Your saved session can be retried.")
            } }
            finally { if (auth.currentUserId == uid) _uiState.value = _uiState.value.copy(loading = false) }
        }
    }

    fun importMaterial(uri: Uri) = action {
        val material = withContext(Dispatchers.IO) { requireNotNull(materialFiles).import(uri) }
        checkOwner()
        _uiState.value = _uiState.value.copy(materials = localStore.materials(), selectedMaterial = material)
    }
    fun selectMaterial(material: SoloMaterial) { if (!_uiState.value.loading) _uiState.value = _uiState.value.copy(selectedMaterial = material, error = null) }

    fun prepareSession(topic: String, durationMinutes: Int, startPage: Int) = action {
        require(localStore.activeSession() == null) { "Finish or resume your active session first." }
        require(topic.isNotBlank()) { "Enter a topic name." }
        require(durationMinutes in SoloConstants.SESSION_LENGTHS_MINUTES) { "Choose a supported session length." }
        val material = _uiState.value.selectedMaterial ?: error("Choose a PDF or TXT first.")
        val ingested = recallAi.ingest(material, topic.trim())
        checkOwner()
        require(ingested.pageCount > 0 && ingested.pageWordCounts.size == ingested.pageCount) { "Material parser returned an invalid page list." }
        require(startPage in 1..ingested.pageCount) { "Start page must be between 1 and ${ingested.pageCount}." }
        localStore.saveMaterial(ingested)
        pendingStart = newSession(ingested, topic.trim(), durationMinutes * 60, startPage)
        _uiState.value = _uiState.value.copy(phase = SoloPhase.COUNTDOWN, selectedMaterial = ingested, materials = localStore.materials(), completedSession = null, rankedRoom = null)
    }

    private fun newSession(material: SoloMaterial, topic: String, duration: Int, page: Int, roomCode: String? = null) = ActiveSoloSession(
        UUID.randomUUID().toString(), material, topic, duration, page, now(), nextCheckpointAtActiveMs = nextDue(0, duration * 1000L), roomCode = roomCode)

    fun beginSession() = action {
        val active = localStore.activeSession() ?: pendingStart ?: error("Session setup expired. Please set it up again.")
        localStore.saveActiveSession(active) // Durable UUID before the first network attempt.
        pendingStart = null
        _uiState.value = _uiState.value.copy(activeSession = active)
        startAuthoritative(active)
    }

    private suspend fun startAuthoritative(active: ActiveSoloSession, recovering: Boolean = false) {
        active.roomCode?.let { localStore.rememberRoomSession(active.sessionId, it) }
        val clock = repository.startSession(uid, active)
        checkOwner()
        require(clock.sessionId == active.sessionId) { "Study service returned another session." }
        val started = active.copy(startedAtMs = now(), serverStartedAtMs = clock.startedAtMs, startConfirmed = true)
        save(started, if (active.isAbandoned) SoloPhase.PAUSED else SoloPhase.READER)
        startTicker()
        if (!foreground || recovering) { markPaused(started); syncPause() }
    }

    fun enterRankedRoom(room: Room, onReady: () -> Unit) = action {
        require(!auth.isGuest) { "Upgrade your account to enter ranked battles." }
        require(uid in room.battleMemberIds) { "You are not a frozen member of this battle." }
        observeRanked(room.code)
        val resultId = room.battleResults[uid]?.sessionId
        if (resultId != null) {
            val records = withTimeout(15_000) { repository.observeRecentSessions(uid).first { list -> list.any { it.sessionId == resultId } } }
            checkOwner()
            _uiState.value = _uiState.value.copy(phase = SoloPhase.RESULTS, completedSession = records.first { it.sessionId == resultId }.copy(roomCode = room.code), activeSession = null)
            onReady(); return@action
        }
        require(room.status == "studying") { "This battle is no longer studying." }
        _uiState.value = _uiState.value.copy(completedSession = null)
        val existing = localStore.activeSession()
        require(existing == null || existing.roomCode == room.code) { "Finish your active solo session first." }
        if (existing != null) {
            require(existing.material.backendMaterialId == room.battleMaterialId && existing.topic == room.battleTopic && existing.durationSeconds == room.battleDurationSeconds && existing.startPage == room.battleStartPage) { "Saved battle settings do not match the frozen room. Please forfeit this session." }
            if (!existing.startConfirmed) startAuthoritative(existing, recovering = true) else save(existing, phaseFor(existing))
        } else {
            val api = ranked ?: error("Ranked study is unavailable in demo mode.")
            val shared = api.downloadRoomMaterial(room.code)
            val material = withContext(Dispatchers.IO) { requireNotNull(materialFiles).importShared(shared, requireNotNull(room.battleMaterialId)) }
            checkOwner()
            val active = newSession(material, requireNotNull(room.battleTopic), requireNotNull(room.battleDurationSeconds), room.battleStartPage ?: 1, room.code)
            localStore.saveActiveSession(active)
            _uiState.value = _uiState.value.copy(activeSession = active)
            startAuthoritative(active)
        }
        onReady()
    }

    private fun observeRanked(code: String) {
        rankedJob?.cancel()
        rankedJob = viewModelScope.launch {
            try { roomRepository?.observeRoom(code)?.collect { room -> checkOwner(); _uiState.value = _uiState.value.copy(rankedRoom = room) } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { reportError(e.message ?: "Could not load ranked results.") }
        }
    }
    fun refreshRankedResults() = action {
        val code = _uiState.value.rankedRoom?.code ?: _uiState.value.completedSession?.roomCode ?: error("Ranked room unavailable.")
        requireNotNull(ranked).settleRoom(code)
        observeRanked(code)
    }
    fun openHistorySession(session: SoloSessionRecord) {
        if (localStore.activeSession() != null) return reportError("Finish your active session before viewing a previous result.")
        val roomCode = session.roomCode ?: localStore.roomForSession(session.sessionId)
        _uiState.value = _uiState.value.copy(phase = SoloPhase.RESULTS, completedSession = session.copy(roomCode = roomCode), rankedRoom = null, error = null)
        roomCode?.let(::observeRanked)
    }
    fun forfeitRankedRoom(room: Room, onFinished: () -> Unit) = action {
        check(uid in room.battleMemberIds) { "You are not a battle member." }
        var active = localStore.activeSession()
        require(active == null || active.roomCode == room.code) { "Finish your active session first." }
        if (active == null) {
            val material = SoloMaterial(UUID.randomUUID().toString(), "Room ${room.code} material", "", "text/plain", false, 1, listOf(0), requireNotNull(room.battleMaterialId))
            active = newSession(material, requireNotNull(room.battleTopic), requireNotNull(room.battleDurationSeconds), room.battleStartPage ?: 1, room.code).copy(isAbandoned = true)
            localStore.saveActiveSession(active)
        }
        active = active.copy(isAbandoned = true); save(active, SoloPhase.PAUSED)
        if (!active.startConfirmed) { startAuthoritative(active); active = requireNotNull(localStore.activeSession()) }
        val saved = repository.finishSession(uid, buildSession(active, true)).copy(roomCode = room.code)
        checkOwner(); localStore.clearActiveSession(); cancelAlarm(); observeRanked(room.code)
        _uiState.value = _uiState.value.copy(phase = SoloPhase.RESULTS, activeSession = null, completedSession = saved)
        onFinished()
    }

    fun updateCurrentPage(page: Int) {
        if (auth.currentUserId != uid) return
        val active = _uiState.value.activeSession ?: return
        val safe = page.coerceIn(1, active.material.pageCount)
        if (safe == active.currentPage) return
        localStore.updateLastPage(active.material.localId, safe)
        save(active.copy(currentPage = safe, lastPageReached = maxOf(active.lastPageReached, safe)))
    }

    private fun markPaused(active: ActiveSoloSession, checkpoint: Boolean = false): ActiveSoloSession {
        val elapsed = elapsed(active)
        val paused = active.copy(pausedAtMs = active.pausedAtMs ?: now(), pausePending = true,
            checkpointId = if (checkpoint) active.checkpointId ?: UUID.randomUUID().toString() else active.checkpointId,
            checkpointActiveElapsedMs = if (checkpoint) elapsed else active.checkpointActiveElapsedMs,
            checkpointIsFinal = if (checkpoint) elapsed >= active.durationSeconds * 1000L else active.checkpointIsFinal)
        save(paused, if (checkpoint) SoloPhase.CHECKPOINT else SoloPhase.PAUSED)
        cancelAlarm()
        return paused
    }

    private suspend fun syncPause(): ActiveSoloSession {
        val active = localStore.activeSession() ?: error("No active session.")
        if (!active.pausePending) return active
        val clock = repository.pauseSession(uid, active.sessionId)
        checkOwner()
        val current = localStore.activeSession() ?: error("No active session.")
        val activeMs = clock.activeSeconds?.times(1000)?.coerceAtLeast(0)
        val observedAt = now()
        val updated = current.copy(pausePending = false,
            startedAtMs = if (activeMs != null) observedAt - activeMs else current.startedAtMs,
            accumulatedPauseMs = if (activeMs != null) 0 else current.accumulatedPauseMs,
            pausedAtMs = if (activeMs != null) observedAt else current.pausedAtMs,
            checkpointActiveElapsedMs = if (current.checkpointActiveElapsedMs != null && activeMs != null) activeMs else current.checkpointActiveElapsedMs,
            checkpointIsFinal = if (activeMs != null && current.checkpointActiveElapsedMs != null) activeMs >= current.durationSeconds * 1000L else current.checkpointIsFinal)
        save(updated)
        return updated
    }

    fun pauseSession() { val active = localStore.activeSession() ?: return; if (_uiState.value.loading || active.pausedAtMs != null) return; markPaused(active); reconcilePause() }
    private fun reconcilePause() = action { syncPause() }
    fun resumeSession() = action {
        var active = localStore.activeSession() ?: error("No active session.")
        if (active.isAbandoned) {
            if (!active.startConfirmed) { startAuthoritative(active); active = requireNotNull(localStore.activeSession()) }
            completeAbandon(active); return@action
        }
        if (!active.startConfirmed) { startAuthoritative(active, recovering = true); return@action }
        active = syncPause()
        require(active.checkpointActiveElapsedMs == null || active.checkpointSubmitted) { "Submit your checkpoint first." }
        val clock = repository.resumeSession(uid, active.sessionId)
        checkOwner()
        val time = now()
        val activeMs = clock.activeSeconds?.times(1000) ?: elapsed(active)
        val demoInterruption = if (clock.activeSeconds == null && active.pausedAtMs?.let { time - it >= 30_000 } == true) 1 else 0
        val resumed = active.copy(startedAtMs = time - activeMs, accumulatedPauseMs = 0, pausedAtMs = null,
            currentSegmentInterruptions = active.currentSegmentInterruptions + demoInterruption,
            pausePending = false, checkpointId = null, checkpointSubmission = null, checkpointSubmitted = false, checkpointActiveElapsedMs = null, checkpointIsFinal = false)
        save(resumed, SoloPhase.READER)
        startTicker()
        if (!foreground) { markPaused(resumed); syncPause() }
    }

    fun onAppBackgrounded() {
        foreground = false
        if (auth.currentUserId != uid) return
        val active = localStore.activeSession() ?: return
        if (!active.startConfirmed || active.pausedAtMs != null) return
        markPaused(active)
        reconcilePause()
    }
    fun onAppForegrounded() { foreground = true; if (auth.currentUserId == uid && localStore.activeSession()?.pausePending == true) reconcilePause() }
    fun onAlarmTriggered() { onAppForegrounded(); refreshSession() }

    fun submitCheckpoint(fromPage: Int, toPage: Int, summary: String, nothingCovered: Boolean) = action {
        var active = localStore.activeSession() ?: error("The active session could not be found.")
        require(active.checkpointActiveElapsedMs != null) { "This checkpoint is no longer active." }
        if (!active.checkpointSubmitted) {
            val submission = active.checkpointSubmission ?: run {
                require(fromPage in 1..active.material.pageCount && toPage in fromPage..active.material.pageCount) { "Enter a valid page range." }
                require(toPage - fromPage + 1 <= SoloConstants.MAX_PAGES_PER_CHECKPOINT) { "A checkpoint covers at most 60 pages." }
                val words = Regex("\\b[\\w'-]+\\b").findAll(summary).count()
                val sentences = summary.trim().split(Regex("(?<=[.!?])\\s+")).filter(String::isNotBlank).size
                require(nothingCovered || (words in 15..150 && sentences in 2..4)) { "Write 15–150 words in 2–4 sentences." }
                CheckpointSubmission(active.checkpointId ?: UUID.randomUUID().toString(), fromPage, toPage, if (nothingCovered) "" else summary.trim(), nothingCovered)
            }
            active = active.copy(checkpointSubmission = submission, checkpointId = submission.checkpointId)
            save(active)
            active = syncPause()
            val serverSegment = repository.scoreCheckpoint(uid, active, submission)
            checkOwner()
            val segment = serverSegment ?: run {
                check(recallAi.isFake) { "Study service did not return an authoritative segment." }
                demoSegment(active, submission)
            }
            checkOwner()
            active = active.copy(completedSegments = active.completedSegments + segment, checkpointSubmitted = true,
                segmentFromPage = (submission.toPage + 1).coerceAtMost(active.material.pageCount),
                segmentStartActiveMs = requireNotNull(active.checkpointActiveElapsedMs), currentSegmentInterruptions = 0,
                nextCheckpointAtActiveMs = nextDue(requireNotNull(active.checkpointActiveElapsedMs), active.durationSeconds * 1000L))
            save(active)
        }
        if (active.checkpointIsFinal) {
            val saved = repository.finishSession(uid, buildSession(active, false)).copy(roomCode = active.roomCode)
            checkOwner()
            localStore.clearActiveSession(); cancelAlarm()
            _uiState.value = _uiState.value.copy(phase = SoloPhase.SEGMENT_RESULT, activeSession = null, lastSegment = saved.segments.lastOrNull(), completedSession = saved)
        } else _uiState.value = _uiState.value.copy(phase = SoloPhase.SEGMENT_RESULT, lastSegment = active.completedSegments.lastOrNull())
    }

    private suspend fun demoSegment(active: ActiveSoloSession, request: CheckpointSubmission): SoloSegmentRecord {
        val seconds = ((requireNotNull(active.checkpointActiveElapsedMs) - active.segmentStartActiveMs) / 1000).coerceAtLeast(0)
        val grade = if (request.nothingCovered) null else recallAi.grade(active.material, active.topic, request.fromPage, request.toPage, request.summary)
        val words = grade?.let { SoloScoring.creditedWords(active.material.pageWordCounts, request.fromPage, request.toPage, it.pagesReflected) } ?: 0
        val score = SoloScoring.scoreSegment(words, seconds, grade?.recallScore ?: 0, active.currentSegmentInterruptions)
        return SoloSegmentRecord(request.fromPage, request.toPage, if (request.nothingCovered) 0 else request.toPage - request.fromPage + 1,
            words, seconds, grade?.recallScore ?: 0, if (seconds > 0) (words * 60 / seconds).toInt() else 0, active.currentSegmentInterruptions, score.points,
            grade?.pagesReflected.orEmpty(), active.material.pageWordCounts, score.cappedWords, score.recallFactor, score.focusFactor,
            grade?.feedback ?: "No pages were recorded for this segment.", grade?.keyPointsMissed.orEmpty(), request.nothingCovered)
    }

    fun continueAfterSegment() {
        if (_uiState.value.completedSession != null) _uiState.value = _uiState.value.copy(phase = SoloPhase.RESULTS)
        else resumeSession()
    }
    fun leaveSession(onComplete: () -> Unit = {}) = action {
        var active = localStore.activeSession() ?: return@action onComplete()
        if (!active.startConfirmed) { startAuthoritative(active); active = requireNotNull(localStore.activeSession()) }
        active = active.copy(isAbandoned = true); save(active)
        completeAbandon(active)
        onComplete()
    }
    private suspend fun completeAbandon(active: ActiveSoloSession) {
        val saved = repository.finishSession(uid, buildSession(active, true)).copy(roomCode = active.roomCode)
        checkOwner()
        localStore.clearActiveSession(); cancelAlarm()
        _uiState.value = _uiState.value.copy(phase = SoloPhase.RESULTS, activeSession = null, completedSession = saved)
    }
    fun runItBack() {
        val session = _uiState.value.completedSession ?: return
        if (session.roomCode != null) return reportError("Create a new room for another ranked battle.")
        val material = localStore.materials().firstOrNull { it.localId == session.materialId } ?: return reportError("The saved material is unavailable on this device.")
        _uiState.value = _uiState.value.copy(selectedMaterial = material)
        prepareSession(session.topic, session.durationSeconds / 60, session.lastPageReached.coerceIn(1, material.pageCount))
    }

    private fun buildSession(active: ActiveSoloSession, abandoned: Boolean) = SoloSessionRecord(active.sessionId, active.topic, active.material.localId,
        active.material.displayName, active.serverStartedAtMs ?: active.startedAtMs, now(), active.durationSeconds, elapsed(active) / 1000, active.startPage,
        active.lastPageReached, active.completedSegments, active.completedSegments.sumOf { it.wordsCovered }, active.completedSegments.sumOf { it.interruptions } + active.currentSegmentInterruptions,
        active.completedSegments.sumOf { it.points }, 0, false, abandoned, LocalDate.now().toString(), roomCode = active.roomCode)

    private fun save(active: ActiveSoloSession, phase: SoloPhase = _uiState.value.phase) {
        checkOwner(); localStore.saveActiveSession(active)
        _uiState.value = _uiState.value.copy(activeSession = active, phase = phase, remainingSeconds = remaining(active),
            lastSegment = if (active.checkpointSubmitted) active.completedSegments.lastOrNull() else _uiState.value.lastSegment)
    }
    fun reportError(message: String) { _uiState.value = _uiState.value.copy(loading = false, error = message) }
    private fun startTicker() {
        if (ticker?.isActive == true) return
        ticker = viewModelScope.launch { while (isActive && _uiState.value.activeSession != null) { delay(SoloConstants.SESSION_TICK_MS); if (foreground) refreshSession() } }
    }
    private fun refreshSession() {
        if (auth.currentUserId != uid || _uiState.value.loading || _uiState.value.phase != SoloPhase.READER) return
        val active = localStore.activeSession() ?: return
        if (!active.startConfirmed || active.pausedAtMs != null) return
        if (elapsed(active) >= active.nextCheckpointAtActiveMs) { markPaused(active, checkpoint = true); reconcilePause() }
        else _uiState.value = _uiState.value.copy(remainingSeconds = remaining(active))
    }
    private fun nextDue(previous: Long, duration: Long): Long {
        val due = previous + Random.nextInt(SoloConstants.CHECKPOINT_INTERVAL_MIN_SECONDS, SoloConstants.CHECKPOINT_INTERVAL_MAX_SECONDS + 1) * 1000L
        return if (due <= duration - SoloConstants.MIN_REMAINING_SECONDS_FOR_CHECKPOINT * 1000L) due else duration
    }
    private fun elapsed(active: ActiveSoloSession) = ((active.pausedAtMs ?: now()) - active.startedAtMs - active.accumulatedPauseMs).coerceAtLeast(0)
    private fun remaining(active: ActiveSoloSession) = ((active.durationSeconds * 1000L - elapsed(active)).coerceAtLeast(0) + 999) / 1000
    private fun cancelAlarm() { appContext?.let(SoloCheckpointAlarm::cancel) }
    override fun onCleared() { cancelAlarm(); super.onCleared() }
}
