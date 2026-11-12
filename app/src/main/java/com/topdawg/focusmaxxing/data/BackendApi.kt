package com.topdawg.focusmaxxing.data

import com.topdawg.focusmaxxing.solo.*
import kotlinx.serialization.Serializable

interface SessionBackend {
    suspend fun activeSessionId(): String? = null
    suspend fun start(session: ActiveSoloSession): SessionClock
    suspend fun pause(sessionId: String): SessionClock
    suspend fun resume(sessionId: String): SessionClock
    suspend fun checkpoint(session: ActiveSoloSession, submission: CheckpointSubmission): SoloSegmentRecord
    suspend fun finish(sessionId: String, abandoned: Boolean): SoloSessionRecord
}

interface RankedBackend {
    suspend fun startRoom(code: String, materialId: String, topic: String, durationSeconds: Int, startPage: Int)
    suspend fun downloadRoomMaterial(code: String): SharedMaterial
    suspend fun settleRoom(code: String)
}

data class SharedMaterial(val bytes: ByteArray, val name: String, val mimeType: String)

@Serializable
data class StartSessionRequest(val sessionId: String, val materialId: String, val materialName: String, val topic: String, val durationSeconds: Int, val startPage: Int, val localMaterialId: String)
@Serializable
data class RoomSessionRequest(val sessionId: String, val localMaterialId: String, val materialName: String)
@Serializable
data class StartRoomRequest(val materialId: String, val topic: String, val durationSeconds: Int, val startPage: Int)
@Serializable
data class FinishRequest(val abandoned: Boolean)
@Serializable
data class SessionCheckpointRequest(val materialId: String, val fromPage: Int, val toPage: Int, val summary: String, val sessionId: String, val checkpointId: String, val nothingCovered: Boolean)
@Serializable
data class SessionCheckpointResponse(val segment: SoloSegmentRecord)

@Serializable
data class ActiveSessionResponse(val session: ActiveSessionSummary? = null)
@Serializable
data class ActiveSessionSummary(val sessionId: String)
