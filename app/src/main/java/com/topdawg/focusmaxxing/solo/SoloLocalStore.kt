package com.topdawg.focusmaxxing.solo

import android.content.Context
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

interface StudyLocalStore {
    val uid: String
    fun materials(): List<SoloMaterial>
    fun saveMaterial(material: SoloMaterial)
    fun updateLastPage(materialId: String, page: Int)
    fun activeSession(): ActiveSoloSession?
    fun saveActiveSession(session: ActiveSoloSession)
    fun clearActiveSession()
    fun roomForSession(sessionId: String): String? = null
    fun rememberRoomSession(sessionId: String, roomCode: String) { }
}

class SoloLocalStore(context: Context, override val uid: String) : StudyLocalStore {
    init { require(uid.isNotBlank()) }
    // Do not migrate the old, unowned preferences: their account cannot be established.
    val accountKey = java.security.MessageDigest.getInstance("SHA-256").digest(uid.toByteArray()).joinToString("") { "%02x".format(it) }
    private val preferences = context.applicationContext.getSharedPreferences("solo_study_$accountKey", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Synchronized
    override fun materials(): List<SoloMaterial> = preferences.getString(KEY_MATERIALS, null)?.let {
        json.decodeFromString(ListSerializer(SoloMaterial.serializer()), it)
    }.orEmpty()

    @Synchronized
    override fun saveMaterial(material: SoloMaterial) {
        val materials = materials().filterNot { it.localId == material.localId }
        preferences.edit().putString(KEY_MATERIALS, json.encodeToString(ListSerializer(SoloMaterial.serializer()), listOf(material) + materials)).apply()
    }

    @Synchronized
    override fun updateLastPage(materialId: String, page: Int) {
        val updated = materials().map { if (it.localId == materialId) it.copy(lastReadPage = page.coerceIn(1, it.pageCount)) else it }
        preferences.edit().putString(KEY_MATERIALS, json.encodeToString(ListSerializer(SoloMaterial.serializer()), updated)).apply()
    }

    @Synchronized
    override fun activeSession(): ActiveSoloSession? = preferences.getString(KEY_ACTIVE_SESSION, null)?.let {
        json.decodeFromString(ActiveSoloSession.serializer(), it)
    }

    @Synchronized
    override fun saveActiveSession(session: ActiveSoloSession) {
        check(preferences.edit().putString(KEY_ACTIVE_SESSION, json.encodeToString(ActiveSoloSession.serializer(), session)).commit()) {
            "Could not persist the session on this device. Free some storage and retry."
        }
    }

    @Synchronized
    override fun clearActiveSession() {
        check(preferences.edit().remove(KEY_ACTIVE_SESSION).commit()) { "Could not clear the saved session. Retry to reconcile the server result." }
    }
    override fun roomForSession(sessionId: String): String? = preferences.getString("room_$sessionId", null)
    override fun rememberRoomSession(sessionId: String, roomCode: String) {
        check(preferences.edit().putString("room_$sessionId", roomCode).commit()) { "Could not persist the ranked session. Free some storage and retry." }
    }

    companion object {
        private const val KEY_MATERIALS = "materials"
        private const val KEY_ACTIVE_SESSION = "active_session"
    }
}
