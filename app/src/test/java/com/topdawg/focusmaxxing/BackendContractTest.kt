package com.topdawg.focusmaxxing

import com.topdawg.focusmaxxing.data.*
import com.topdawg.focusmaxxing.solo.*
import com.topdawg.focusmaxxing.solo.ai.BackendRecallAiService
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.RequestBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class BackendContractTest {
    private val material = SoloMaterial("local", "notes.txt", "private", "text/plain", false, 1, listOf(300), "remote")
    private val active = ActiveSoloSession("00000000-0000-0000-0000-000000000001", material, "Cells", 1500, 1, 1000, nextCheckpointAtActiveMs = 1500000)
    private class RecordingTransport : BackendTransport {
        val calls = mutableListOf<Triple<String, String?, Boolean>>()
        var response = "{}"
        var binary: BackendResponse? = null
        override suspend fun request(path: String, body: RequestBody?, get: Boolean): BackendResponse {
            calls += Triple(path, body?.let { Buffer().apply { it.writeTo(this) }.readUtf8() }, get)
            return binary ?: BackendResponse(response.toByteArray())
        }
    }
    @Test fun startAndCheckpointUseStableIdsWithoutTrustedTimeOrProgression() = runTest {
        val transport = RecordingTransport()
        val api = BackendRecallAiService(transport)
        transport.response = """{"sessionId":"${active.sessionId}","startedAtMs":1234}"""
        api.start(active); api.start(active)
        assertEquals(transport.calls[0], transport.calls[1])
        val start = Json.parseToJsonElement(transport.calls.first().second!!).jsonObject
        assertEquals(setOf("sessionId", "materialId", "materialName", "topic", "durationSeconds", "startPage", "localMaterialId"), start.keys)
        val segment = SoloSegmentRecord(1, 1, 0, 0, 600, 0, 0, 0, 0, feedback = "No content", keyPointsMissed = emptyList(), didNotCoverAnything = true)
        transport.response = """{"segment":${Json.encodeToString(segment)}}"""
        val submission = CheckpointSubmission("stable-checkpoint", 1, 1, "", true)
        assertEquals(segment, api.checkpoint(active, submission))
        val checkpoint = Json.parseToJsonElement(transport.calls.last().second!!).jsonObject
        assertEquals("stable-checkpoint", checkpoint["checkpointId"]!!.jsonPrimitive.content)
        assertTrue(checkpoint["nothingCovered"]!!.jsonPrimitive.boolean)
        assertFalse(checkpoint.keys.any { it in listOf("xp", "rp", "points", "activeSeconds", "elapsedMs", "recallScore") })
    }
    @Test fun finishSendsOnlyAbandonFlagAndDecodesServerBreakdown() = runTest {
        val transport = RecordingTransport()
        val session = SoloSessionRecord(active.sessionId, "Cells", "local", "notes.txt", 1000, 1501000, 1500, 1500, 1, 1, emptyList(), 0, 0, 0, 4, true, false, "2026-11-12", 1004, "Silver", dawgScore = 84.0, completionScore = 100.0, recallScore = 60.0, consistencyScore = 80.0)
        transport.response = Json.encodeToString(session)
        val result = BackendRecallAiService(transport).finish(active.sessionId, false)
        assertEquals("/sessions/${active.sessionId}/finish", transport.calls.single().first)
        assertEquals("""{"abandoned":false}""", transport.calls.single().second)
        assertEquals(84.0, result.dawgScore!!, 0.001)
        assertEquals(100.0, result.completionScore!!, 0.001)
        assertEquals(4, result.totalPoints)
    }
    @Test fun pauseAndResumeHaveNoBodyAndRoomSessionsUseFrozenSettings() = runTest {
        val transport = RecordingTransport().apply { response = """{"sessionId":"${active.sessionId}","status":"paused","activeSeconds":51}""" }
        val api = BackendRecallAiService(transport)
        assertEquals(51L, api.pause(active.sessionId).activeSeconds)
        api.resume(active.sessionId)
        assertNull(transport.calls[0].second); assertNull(transport.calls[1].second)
        api.start(active.copy(roomCode = "ABC123"))
        val call = transport.calls.last()
        assertEquals("/rooms/ABC123/sessions", call.first)
        assertEquals(setOf("sessionId", "localMaterialId", "materialName"), Json.parseToJsonElement(call.second!!).jsonObject.keys)
    }
    @Test fun rankedStartAndDownloadKeepOriginalBytes() = runTest {
        val transport = RecordingTransport()
        val api = BackendRecallAiService(transport)
        api.startRoom("ABC123", "remote", "Cells", 1500, 1)
        val payload = Json.parseToJsonElement(transport.calls.single().second!!).jsonObject
        assertEquals("remote", payload["materialId"]!!.jsonPrimitive.content)
        val original = byteArrayOf(37, 80, 68, 70, 0, 10, -1)
        transport.binary = BackendResponse(original, "application/pdf", "attachment")
        val downloaded = api.downloadRoomMaterial("ABC123")
        assertArrayEquals(original, downloaded.bytes)
        assertEquals("application/pdf", downloaded.mimeType)
        assertTrue(transport.calls.last().third)
    }
    @Test fun productionDoesNotFallBackToDevAuthOrAllowInsecureRemoteUrls() = runTest {
        val missingToken = AuthenticatedBackendTransport("https://example.invalid", { "uid" }, { null })
        assertTrue(runCatching { missingToken.request("/sessions/start") }.exceptionOrNull() is IllegalStateException)
        var uid = "first"
        val switched = AuthenticatedBackendTransport("https://example.invalid", { uid }, { uid = "second"; "token" })
        assertTrue(runCatching { switched.request("/sessions/start") }.isFailure)
        assertFalse(validBackendUrl("", false))
        assertFalse(validBackendUrl("http://example.com", false))
        assertFalse(validBackendUrl("http://example.com", true))
        assertTrue(validBackendUrl("http://10.0.2.2:8000", true))
        assertTrue(validBackendUrl("https://api.example.com/v1", false))
        assertFalse(validBackendUrl("https://user:pass@example.com", false))
        assertNotNull(appConfigurationError(false, true, false, "", true))
        assertNotNull(appConfigurationError(true, false, true, "", false))
        assertNotNull(appConfigurationError(true, true, true, "https://example.com", false))
        assertNull(appConfigurationError(true, true, false, "", false))
        assertNull(appConfigurationError(false, false, true, "https://example.com", false))
    }
    @Test fun lostSessionDiscoveryUsesAuthenticatedGetAndHandlesNoActiveSession() = runTest {
        val transport = RecordingTransport().apply { response = """{"session":null}""" }
        val api = BackendRecallAiService(transport)
        assertNull(api.activeSessionId())
        transport.response = """{"session":{"sessionId":"${active.sessionId}","topic":"Cells","status":"paused"}}"""
        assertEquals(active.sessionId, api.activeSessionId())
        assertTrue(transport.calls.all { it.first == "/sessions/active" && it.second == null && it.third })
    }
}
