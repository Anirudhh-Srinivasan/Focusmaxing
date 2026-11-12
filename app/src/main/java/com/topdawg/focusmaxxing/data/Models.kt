package com.topdawg.focusmaxxing.data

import com.google.firebase.firestore.DocumentSnapshot

data class UserProfile(
    val uid: String,
    val username: String,
    val isGuest: Boolean,
    val rank: String = "Bronze",
    val rp: Int = 0,
    val xp: Int = 0,
    val streak: Int = 0,
    val battlesPlayed: Int = 0,
    val sessionsPlayed: Int = 0,
    val lastCountedSessionDate: String? = null,
    val soloPointsDate: String? = null,
    val soloPointsToday: Int = 0
)

data class Room(
    val code: String,
    val name: String,
    val hostId: String,
    val isPublic: Boolean,
    val capacity: Int,
    val status: String = "waiting",
    val players: List<RoomPlayer> = emptyList(),
    val playerCount: Int = players.size,
    val battleMemberIds: List<String> = emptyList(),
    val battleMaterialId: String? = null,
    val battleTopic: String? = null,
    val battleDurationSeconds: Int? = null,
    val battleStartPage: Int? = null,
    val battleRpDeltas: Map<String, Int> = emptyMap(),
    val battleSettledAtMs: Long? = null,
    val battleResults: Map<String, BattleResult> = emptyMap()
)

data class BattleResult(val sessionId: String?, val dawgScore: Double, val abandoned: Boolean)

data class RoomPlayer(val uid: String, val username: String, val rank: String, val joinedAt: Long)

data class FriendRequest(val id: String, val fromUid: String, val fromUsername: String, val toUid: String, val toUsername: String)

fun DocumentSnapshot.toRoom(players: List<RoomPlayer> = emptyList()) = Room(
    id, getString("name") ?: "Room", getString("hostId") ?: "", getBoolean("isPublic") ?: false,
    (getLong("capacity") ?: 3).toInt(), getString("status") ?: "waiting", players,
    (getLong("playerCount") ?: players.size.toLong()).toInt(),
    (get("battleMemberIds") as? List<*>)?.filterIsInstance<String>().orEmpty(),
    getString("battleMaterialId"), getString("battleTopic"),
    getLong("battleDurationSeconds")?.toInt(), getLong("battleStartPage")?.toInt(),
    (get("battleRpDeltas") as? Map<*, *>)?.entries?.mapNotNull { (k, v) -> if (k is String && v is Number) k to v.toInt() else null }?.toMap().orEmpty(),
    getLong("battleSettledAtMs"),
    (get("battleResults") as? Map<*, *>)?.entries?.mapNotNull { (k, v) ->
        val result = v as? Map<*, *> ?: return@mapNotNull null
        if (k !is String) null else k to BattleResult(result["sessionId"] as? String, (result["dawgScore"] as? Number)?.toDouble() ?: 0.0, result["abandoned"] as? Boolean ?: false)
    }?.toMap().orEmpty()
)

fun DocumentSnapshot.toUserProfile(): UserProfile = UserProfile(
    uid = id,
    username = getString("username") ?: "unknown",
    isGuest = getBoolean("isGuest") ?: false,
    rank = getString("dawgRank") ?: "Bronze",
    rp = getLong("rp")?.toInt() ?: 0,
    xp = getLong("xp")?.toInt() ?: 0,
    streak = getLong("streak")?.toInt() ?: 0,
    battlesPlayed = getLong("battlesPlayed")?.toInt() ?: 0,
    sessionsPlayed = getLong("sessionsPlayed")?.toInt() ?: 0,
    lastCountedSessionDate = getString("lastCountedSessionDate"),
    soloPointsDate = getString("soloPointsDate"),
    soloPointsToday = getLong("soloPointsToday")?.toInt() ?: 0
)
