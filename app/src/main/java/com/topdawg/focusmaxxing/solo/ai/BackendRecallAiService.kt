package com.topdawg.focusmaxxing.solo.ai

import com.topdawg.focusmaxxing.data.*
import com.topdawg.focusmaxxing.solo.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

@Serializable private data class MaterialResponse(val materialId: String, val pageCount: Int, val pageWordCounts: List<Int>)

/** A single authenticated transport for material, session and ranked-room endpoints. */
class BackendRecallAiService(private val transport: BackendTransport) : RecallAiService, SessionBackend, RankedBackend {
    override val isFake = false
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private suspend inline fun <reified T> post(path: String, value: T) = transport.request(path, json.encodeToString(value).toRequestBody("application/json".toMediaType())).text()

    override suspend fun activeSessionId(): String? = json.decodeFromString<ActiveSessionResponse>(transport.request("/sessions/active", get = true).text()).session?.sessionId

    override suspend fun ingest(material: SoloMaterial, topic: String): SoloMaterial {
        val file = File(material.localPath)
        check(file.isFile) { "The saved study material is missing from this device." }
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("topic", topic)
            .addFormDataPart("file", material.displayName, file.asRequestBody(material.mimeType.toMediaType())).build()
        val result = json.decodeFromString<MaterialResponse>(transport.request("/materials", body).text())
        return material.copy(backendMaterialId = result.materialId, pageCount = result.pageCount, pageWordCounts = result.pageWordCounts)
    }

    override suspend fun grade(material: SoloMaterial, topic: String, fromPage: Int, toPage: Int, summary: String): RecallGrade =
        error("Real checkpoints require an authoritative session and stable checkpoint ID.")

    override suspend fun start(session: ActiveSoloSession): SessionClock {
        val response = if (session.roomCode != null) post("/rooms/${session.roomCode}/sessions", RoomSessionRequest(session.sessionId, session.material.localId, session.material.displayName))
        else post("/sessions/start", StartSessionRequest(session.sessionId, requireNotNull(session.material.backendMaterialId), session.material.displayName, session.topic, session.durationSeconds, session.startPage, session.material.localId))
        return json.decodeFromString(response)
    }
    override suspend fun pause(sessionId: String): SessionClock = json.decodeFromString(transport.request("/sessions/$sessionId/pause").text())
    override suspend fun resume(sessionId: String): SessionClock = json.decodeFromString(transport.request("/sessions/$sessionId/resume").text())
    override suspend fun checkpoint(session: ActiveSoloSession, submission: CheckpointSubmission): SoloSegmentRecord {
        val body = SessionCheckpointRequest(requireNotNull(session.material.backendMaterialId), submission.fromPage, submission.toPage, submission.summary, session.sessionId, submission.checkpointId, submission.nothingCovered)
        return json.decodeFromString<SessionCheckpointResponse>(post("/checkpoint/score", body)).segment
    }
    override suspend fun finish(sessionId: String, abandoned: Boolean): SoloSessionRecord = json.decodeFromString(post("/sessions/$sessionId/finish", FinishRequest(abandoned)))
    override suspend fun startRoom(code: String, materialId: String, topic: String, durationSeconds: Int, startPage: Int) {
        post("/rooms/$code/start", StartRoomRequest(materialId, topic, durationSeconds, startPage))
    }
    override suspend fun downloadRoomMaterial(code: String): SharedMaterial {
        val result = transport.request("/rooms/$code/material", get = true)
        val pdf = result.contentType.substringBefore(';') == "application/pdf"
        val name = Regex("filename=\"?([^\";]+)").find(result.disposition.orEmpty())?.groupValues?.get(1)?.substringAfterLast('/')
            ?: "Room $code.${if (pdf) "pdf" else "txt"}"
        return SharedMaterial(result.bytes, name, result.contentType)
    }
    override suspend fun settleRoom(code: String) { transport.request("/rooms/$code/settle") }
}
