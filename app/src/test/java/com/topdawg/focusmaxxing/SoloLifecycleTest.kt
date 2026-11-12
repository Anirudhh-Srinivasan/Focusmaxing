package com.topdawg.focusmaxxing

import androidx.lifecycle.ViewModelStore
import com.topdawg.focusmaxxing.data.*
import com.topdawg.focusmaxxing.solo.*
import com.topdawg.focusmaxxing.solo.ai.RecallAiService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class SoloLifecycleTest {
    @get:Rule val main = MainDispatcherRule()
    private val material = SoloMaterial("local", "notes.txt", "/private/notes.txt", "text/plain", false, 3, listOf(300, 300, 300), "backend")
    private val summary = "Cells turn nutrients into energy using several connected chemical reactions. These processes support growth and maintain the structures needed for life."

    private class MemoryStore(override val uid: String) : StudyLocalStore {
        var active: ActiveSoloSession? = null
        var savedMaterials = emptyList<SoloMaterial>()
        override fun materials() = savedMaterials
        override fun saveMaterial(material: SoloMaterial) { savedMaterials = listOf(material) }
        override fun updateLastPage(materialId: String, page: Int) { }
        override fun activeSession() = active
        override fun saveActiveSession(session: ActiveSoloSession) { active = session }
        override fun clearActiveSession() { active = null }
    }
    private val ai = object : RecallAiService {
        override val isFake = false
        override suspend fun ingest(material: SoloMaterial, topic: String) = material
        override suspend fun grade(material: SoloMaterial, topic: String, fromPage: Int, toPage: Int, summary: String): RecallGrade = error("Real sessions must never use local grading")
    }
    private class Server(private val time: () -> Long) : SoloRepository {
        val starts = mutableListOf<ActiveSoloSession>()
        val checkpoints = mutableListOf<CheckpointSubmission>()
        val calls = mutableListOf<String>()
        val records = MutableStateFlow(emptyList<SoloSessionRecord>())
        var startFailure = false
        var checkpointFailure = false
        var finishFailure = false
        var recovered: SoloSessionRecord? = null
        var paused = false
        var activeSeconds = 0L
        private var runningSince = 0L
        private fun active() = activeSeconds + if (paused) 0 else (time() - runningSince) / 1000
        override suspend fun startSession(uid: String, session: ActiveSoloSession): SessionClock {
            if (starts.isEmpty()) runningSince = time()
            starts += session; calls += "start"
            if (startFailure) { startFailure = false; throw IOException("Start response lost") }
            return SessionClock(session.sessionId, starts.first().startedAtMs)
        }
        override suspend fun pauseSession(uid: String, sessionId: String): SessionClock {
            calls += "pause"
            if (!paused) { activeSeconds = active(); paused = true }
            return SessionClock(sessionId, activeSeconds = activeSeconds, status = "paused")
        }
        override suspend fun resumeSession(uid: String, sessionId: String): SessionClock {
            calls += "resume"; if (paused) { runningSince = time(); paused = false }
            return SessionClock(sessionId, activeSeconds = active())
        }
        override suspend fun scoreCheckpoint(uid: String, session: ActiveSoloSession, submission: CheckpointSubmission): SoloSegmentRecord {
            check(paused); calls += "checkpoint"; checkpoints += submission
            if (checkpointFailure) { checkpointFailure = false; throw IOException("Checkpoint response lost") }
            return SoloSegmentRecord(submission.fromPage, submission.toPage, 1, 300, activeSeconds, 80, 20, 0, 5,
                pagesReflected = listOf(1), feedback = "Server grade", keyPointsMissed = emptyList(), didNotCoverAnything = submission.nothingCovered)
        }
        override suspend fun finishSession(uid: String, session: SoloSessionRecord): SoloSessionRecord {
            calls += "finish"
            val result = records.value.firstOrNull { it.sessionId == session.sessionId } ?: session.copy(totalPoints = 7, xpAfter = 1007, rankAfter = "Silver", counted = true).also { records.value = listOf(it) }
            if (finishFailure) { finishFailure = false; throw IOException("Finish response lost") }
            return result
        }
        override fun observeRecentSessions(uid: String) = records
        override suspend fun abandonUnfinishedServerSession(uid: String): SoloSessionRecord? {
            calls += "recover"
            return recovered
        }
    }
    private suspend fun setup(scope: TestScope, startFailure: Boolean = false): Triple<SoloViewModel, MemoryStore, Server> {
        val fake = FakeRepositories(); fake.signInEmail("reader@example.com", "password"); val uid = fake.currentUserId!!
        fake.claimUsername(uid, "reader")
        val store = MemoryStore(uid).apply { saveMaterial(material) }
        val server = Server { scope.testScheduler.currentTime + 10000 }.apply { this.startFailure = startFailure }
        val vm = SoloViewModel(null, fake, server, store, null, ai, now = { scope.testScheduler.currentTime + 10000 })
        scope.runCurrent(); vm.prepareSession("Cells", 25, 1); scope.runCurrent(); vm.beginSession(); scope.runCurrent()
        return Triple(vm, store, server)
    }
    private fun clear(vm: SoloViewModel) { ViewModelStore().apply { put("test", vm); clear() } }

    @Test fun retryStartReusesDurableUuidAndReconcilesBeforeReading() = runTest(main.dispatcher) {
        val (vm, store, server) = setup(this, startFailure = true)
        val id = store.active!!.sessionId
        assertEquals(SoloPhase.PAUSED, vm.uiState.value.phase)
        vm.resumeSession(); runCurrent()
        assertEquals(listOf(id, id), server.starts.map { it.sessionId })
        assertEquals(SoloPhase.PAUSED, vm.uiState.value.phase)
        assertTrue(store.active!!.startConfirmed)
        vm.resumeSession(); runCurrent(); assertEquals(SoloPhase.READER, vm.uiState.value.phase)
        clear(vm)
    }

    @Test fun backgroundPauseNeedsExplicitResumeAndDoesNotCountAwayTime() = runTest(main.dispatcher) {
        val (vm, store, server) = setup(this)
        advanceTimeBy(10_000); runCurrent()
        vm.onAppBackgrounded(); runCurrent()
        val remaining = vm.uiState.value.remainingSeconds
        advanceTimeBy(120_000); runCurrent(); vm.onAppForegrounded(); runCurrent()
        assertEquals(SoloPhase.PAUSED, vm.uiState.value.phase)
        assertEquals(remaining, vm.uiState.value.remainingSeconds)
        assertFalse(server.calls.contains("resume"))
        vm.resumeSession(); runCurrent()
        assertNull(store.active!!.pausedAtMs); assertEquals(SoloPhase.READER, vm.uiState.value.phase)
        assertEquals(10L, server.activeSeconds)
        clear(vm)
    }

    @Test fun recoveredStartAnchorsTimerToServerElapsedEvenWhenLocalStartWasLost() = runTest(main.dispatcher) {
        val (vm, _, server) = setup(this, startFailure = true)
        server.activeSeconds = 600; server.paused = true
        vm.resumeSession(); runCurrent()
        assertEquals(900L, vm.uiState.value.remainingSeconds)
        vm.resumeSession(); runCurrent(); advanceTimeBy(1001); runCurrent()
        assertEquals(899L, vm.uiState.value.remainingSeconds)
        clear(vm)
    }

    @Test fun checkpointRetryKeepsPayloadAndResultStaysPausedUntilContinue() = runTest(main.dispatcher) {
        val (vm, store, server) = setup(this)
        store.active = store.active!!.copy(nextCheckpointAtActiveMs = 1000)
        advanceTimeBy(1001); runCurrent(); assertEquals(SoloPhase.CHECKPOINT, vm.uiState.value.phase)
        server.checkpointFailure = true
        vm.submitCheckpoint(1, 1, summary, false); runCurrent()
        val persisted = store.active!!.checkpointSubmission
        vm.submitCheckpoint(2, 3, "changed retry", true); runCurrent()
        assertEquals(listOf(persisted, persisted), server.checkpoints)
        assertEquals(1, store.active!!.completedSegments.size)
        assertEquals("Server grade", vm.uiState.value.lastSegment!!.feedback)
        assertEquals(SoloPhase.SEGMENT_RESULT, vm.uiState.value.phase)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(SoloPhase.SEGMENT_RESULT, vm.uiState.value.phase); assertTrue(server.paused)
        vm.continueAfterSegment(); runCurrent()
        assertEquals(SoloPhase.READER, vm.uiState.value.phase); assertFalse(server.paused)
        clear(vm)
    }

    @Test fun finalFinishRetryDoesNotGradeOrAppendAgainAndUsesServerAward() = runTest(main.dispatcher) {
        val (vm, store, server) = setup(this)
        store.active = store.active!!.copy(nextCheckpointAtActiveMs = 1500000)
        advanceTimeBy(1_500_001); runCurrent()
        server.finishFailure = true
        vm.submitCheckpoint(1, 1, summary, false); runCurrent()
        assertTrue(store.active!!.checkpointSubmitted)
        vm.submitCheckpoint(1, 1, summary, false); runCurrent()
        assertEquals(1, server.checkpoints.size); assertEquals(2, server.calls.count { it == "finish" })
        assertNull(store.active)
        assertEquals(7, vm.uiState.value.completedSession!!.totalPoints)
        assertEquals(1007, vm.uiState.value.completedSession!!.xpAfter)
        clear(vm)
    }

    @Test fun restartRetainsCheckpointIdAndCannotDisplayAnotherAccountsState() = runTest(main.dispatcher) {
        val fake = FakeRepositories(); fake.signInEmail("one@example.com", "password")
        val uid = fake.currentUserId!!
        val store = MemoryStore(uid).apply {
            saveMaterial(material)
            active = ActiveSoloSession("session", material, "Cells", 1500, 1, 1000, nextCheckpointAtActiveMs = 1000,
                pausedAtMs = 2000, checkpointActiveElapsedMs = 1000, checkpointId = "stable", startConfirmed = true)
        }
        val server = Server { testScheduler.currentTime + 10000 }
        val vm = SoloViewModel(null, fake, server, store, null, ai)
        runCurrent(); assertEquals("stable", vm.uiState.value.activeSession!!.checkpointId)
        fake.signInEmail("two@example.com", "password"); runCurrent()
        assertNull(vm.uiState.value.activeSession); assertTrue(vm.uiState.value.materials.isEmpty())
        assertEquals("stable", store.active!!.checkpointId)
        clear(vm)
    }

    @Test fun realAiCannotFallBackToLocallyCalculatedCheckpointAwards() = runTest(main.dispatcher) {
        val fake = FakeRepositories(); fake.signInEmail("reader@example.com", "password"); val uid = fake.currentUserId!!
        fake.claimUsername(uid, "reader")
        val store = MemoryStore(uid).apply { saveMaterial(material) }
        val vm = SoloViewModel(null, fake, fake, store, null, ai, now = { testScheduler.currentTime + 10000 })
        runCurrent(); vm.prepareSession("Cells", 25, 1); runCurrent(); vm.beginSession(); runCurrent()
        store.active = store.active!!.copy(nextCheckpointAtActiveMs = 1000)
        advanceTimeBy(1001); runCurrent(); vm.submitCheckpoint(1, 1, summary, false); runCurrent()
        assertTrue(vm.uiState.value.error!!.contains("authoritative segment"))
        assertEquals(0, fake.getProfile(uid)!!.xp)
        assertTrue(store.active!!.completedSegments.isEmpty())
        clear(vm)
    }
    @Test fun explicitLostSessionRecoveryCannotDiscardAnExistingLocalSession() = runTest(main.dispatcher) {
        val (vm, store, server) = setup(this)
        vm.finishUnfinishedServerSession(); runCurrent()
        assertFalse(server.calls.contains("recover"))
        assertNotNull(store.active)
        assertTrue(vm.uiState.value.error!!.contains("local session"))
        val active = store.active!!
        server.recovered = SoloSessionRecord(active.sessionId, "Cells", "local", "notes.txt", 0, 10000, 1500,
            600, 1, 1, emptyList(), 0, 0, 0, 0, true, true, "2026-11-12")
        store.clearActiveSession()
        vm.finishUnfinishedServerSession(); runCurrent()
        assertEquals(SoloPhase.RESULTS, vm.uiState.value.phase)
        assertEquals(server.recovered, vm.uiState.value.completedSession)
        assertEquals(1, server.calls.count { it == "recover" })
        clear(vm)
    }
}
