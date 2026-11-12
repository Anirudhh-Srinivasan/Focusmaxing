package com.topdawg.focusmaxxing.data

import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.topdawg.focusmaxxing.solo.SoloConstants
import com.topdawg.focusmaxxing.solo.SoloSegmentRecord
import com.topdawg.focusmaxxing.solo.ActiveSoloSession
import com.topdawg.focusmaxxing.solo.CheckpointSubmission
import com.topdawg.focusmaxxing.solo.SoloSessionRecord
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

class FirebaseSoloRepository(private val db: FirebaseFirestore, private val backend: SessionBackend, private val auth: AuthRepository) : SoloRepository {
    private fun requireOwner(uid: String) { check(uid == auth.currentUserId) { "Your account changed. Please sign in again." } }
    override suspend fun abandonUnfinishedServerSession(uid: String): SoloSessionRecord? {
        requireOwner(uid)
        val sessionId = backend.activeSessionId() ?: return null
        requireOwner(uid)
        return backend.finish(sessionId, true).also { requireOwner(uid) }
    }
    override suspend fun startSession(uid: String, session: ActiveSoloSession) = run { requireOwner(uid); backend.start(session).also { requireOwner(uid) } }
    override suspend fun pauseSession(uid: String, sessionId: String) = run { requireOwner(uid); backend.pause(sessionId).also { requireOwner(uid) } }
    override suspend fun resumeSession(uid: String, sessionId: String) = run { requireOwner(uid); backend.resume(sessionId).also { requireOwner(uid) } }
    override suspend fun scoreCheckpoint(uid: String, session: ActiveSoloSession, submission: CheckpointSubmission) = run { requireOwner(uid); backend.checkpoint(session, submission).also { requireOwner(uid) } }
    override suspend fun finishSession(uid: String, session: SoloSessionRecord): SoloSessionRecord {
        requireOwner(uid)
        return backend.finish(session.sessionId, session.abandoned).also { requireOwner(uid) }
    }

    override fun observeRecentSessions(uid: String): Flow<List<SoloSessionRecord>> = callbackFlow {
        requireOwner(uid)
        val listener = db.collection("users").document(uid).collection("sessions")
            .orderBy("endedAtMs", com.google.firebase.firestore.Query.Direction.DESCENDING)
            .limit(SoloConstants.HISTORY_LIMIT.toLong())
            .addSnapshotListener { snapshot, error ->
                if (error != null) close(error)
                else trySend(snapshot?.documents.orEmpty().map { it.toSoloSession() })
            }
        awaitClose { listener.remove() }
    }

    private fun DocumentSnapshot.toSoloSession(): SoloSessionRecord {
        val segmentMaps = get("segments") as? List<*> ?: emptyList<Any>()
        return SoloSessionRecord(
            sessionId = getString("sessionId") ?: id,
            topic = getString("topic") ?: "",
            materialId = getString("materialId") ?: "",
            materialName = getString("materialName") ?: "",
            startedAtMs = getLong("startedAtMs") ?: 0L,
            endedAtMs = getLong("endedAtMs") ?: 0L,
            durationSeconds = (getLong("durationSeconds") ?: 0L).toInt(),
            activeSeconds = getLong("activeSeconds") ?: 0L,
            startPage = (getLong("startPage") ?: 1L).toInt(),
            lastPageReached = (getLong("lastPageReached") ?: 1L).toInt(),
            segments = segmentMaps.mapNotNull { raw ->
                val map = raw as? Map<*, *> ?: return@mapNotNull null
                SoloSegmentRecord(
                    fromPage = map.long("fromPage").toInt(),
                    toPage = map.long("toPage").toInt(),
                    pagesCovered = map.long("pagesCovered").toInt(),
                    wordsCovered = map.long("wordsCovered").toInt(),
                    activeSeconds = map.long("activeSeconds"),
                    recallScore = map.long("recallScore").toInt(),
                    paceWpm = map.long("paceWpm").toInt(),
                    interruptions = map.long("interruptions").toInt(),
                    points = map.long("points").toInt(),
                    pagesReflected = (map["pagesReflected"] as? List<*>)?.mapNotNull { (it as? Number)?.toInt() }.orEmpty(),
                    pageWordCounts = (map["pageWordCounts"] as? List<*>)?.mapNotNull { (it as? Number)?.toInt() }.orEmpty(),
                    cappedWords = map.long("cappedWords").toInt(),
                    recallFactor = map.decimal("recallFactor"),
                    focusFactor = map.decimal("focusFactor"),
                    feedback = map["feedback"] as? String ?: "",
                    keyPointsMissed = (map["keyPointsMissed"] as? List<*>)?.mapNotNull { it as? String }.orEmpty(),
                    didNotCoverAnything = map["didNotCoverAnything"] as? Boolean ?: false
                )
            },
            totalWordsCovered = (getLong("totalWordsCovered") ?: 0L).toInt(),
            interruptions = (getLong("interruptions") ?: 0L).toInt(),
            rawPoints = (getLong("rawPoints") ?: 0L).toInt(),
            totalPoints = (getLong("totalPoints") ?: 0L).toInt(),
            counted = getBoolean("counted") ?: false,
            abandoned = getBoolean("abandoned") ?: false,
            dateKey = getString("dateKey") ?: "1970-01-01",
            xpAfter = (getLong("xpAfter") ?: 0L).toInt(),
            rankAfter = getString("rankAfter") ?: "Bronze",
            dawgScore = (get("dawgScore") as? Number)?.toDouble(),
            roomCode = getString("roomCode"),
            completionScore = (get("completionScore") as? Number)?.toDouble(),
            recallScore = (get("recallScore") as? Number)?.toDouble(),
            consistencyScore = (get("consistencyScore") as? Number)?.toDouble()
        )
    }

    private fun Map<*, *>.long(key: String): Long = (this[key] as? Number)?.toLong() ?: 0L
    private fun Map<*, *>.decimal(key: String): Double = (this[key] as? Number)?.toDouble() ?: 0.0
}
