package com.topdawg.focusmaxxing

import com.topdawg.focusmaxxing.data.*
import com.topdawg.focusmaxxing.solo.*
import com.topdawg.focusmaxxing.viewmodels.friendsLeaderboard
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class FakeRepositoriesTest {
    private suspend fun FakeRepositories.player(name: String): String {
        signInEmail("$name@example.com", "password")
        val uid = currentUserId!!; claimUsername(uid, name); return uid
    }
    @Test fun usernameCannotBeStolenOrRenamed() = runTest {
        val fake = FakeRepositories(); val one = fake.player("first")
        val two = fake.player("second")
        assertTrue(runCatching { fake.claimUsername(two, "first") }.isFailure)
        assertTrue(runCatching { fake.claimUsername(one, "changed") }.isFailure)
    }
    @Test fun repeatedHostDepartureHandsOffOnceAndLastPlayerClosesRoom() = runTest {
        val fake = FakeRepositories(); val host = fake.player("host")
        val room = fake.createRoom("squad", true)
        val member = fake.player("member"); fake.joinRoom(room.code)
        fake.signInEmail("host@example.com", "password"); fake.leaveRoom(room.code); fake.leaveRoom(room.code)
        val handed = fake.observeRoom(room.code).first()!!
        assertEquals(member, handed.hostId); assertEquals(1, handed.playerCount)
        assertFalse(handed.players.any { it.uid == host })
        fake.signInEmail("member@example.com", "password"); fake.leaveRoom(room.code)
        assertNull(fake.observeRoom(room.code).first())
    }
    @Test fun friendRequestRetryAndAcceptAreIdempotentAndRemovalIsSymmetric() = runTest {
        val fake = FakeRepositories(); val from = fake.player("sender"); val to = fake.player("receiver")
        fake.signInEmail("sender@example.com", "password"); fake.sendRequest("receiver"); fake.sendRequest("receiver")
        fake.signInEmail("receiver@example.com", "password")
        val incoming = fake.observeRequests().first(); assertEquals(1, incoming.size)
        fake.respond(incoming.single().id, true); fake.respond(incoming.single().id, true)
        assertEquals(listOf(from), fake.observeFriends().first().map { it.uid })
        fake.removeFriend(from); assertTrue(fake.observeFriends().first().isEmpty())
        fake.signInEmail("sender@example.com", "password"); assertTrue(fake.observeFriends().first().isEmpty())
        assertNotEquals(from, to)
    }
    @Test fun sessionFinishRetryCreditsXpOnlyOnceAndHistoryIsAccountScoped() = runTest {
        val fake = FakeRepositories(); val uid = fake.player("reader")
        val record = SoloSessionRecord("session", "Topic", "material", "notes.txt", 0, 1500000, 1500, 1500, 1, 1,
            emptyList(), 300, 0, 10, 0, false, false, "2026-11-12")
        val first = fake.finishSession(uid, record)
        assertEquals(first, fake.finishSession(uid, record.copy(rawPoints = 999)))
        assertEquals(10, fake.getProfile(uid)!!.xp)
        val other = fake.player("other"); assertTrue(fake.observeRecentSessions(other).first().isEmpty())
        assertTrue(runCatching { fake.finishSession(uid, record) }.isFailure)
    }
    @Test fun leaderboardUsesXpTiersWithStableTiesAndNoDuplicateSelf() {
        val one = UserProfile("a", "alpha", false, xp = 1000, rp = -4)
        val two = UserProfile("b", "beta", false, xp = 1000, rp = 99)
        assertEquals(listOf(one, two), friendsLeaderboard(one, listOf(two, one)))
        assertEquals(DawgRank.SILVER, SoloScoring.rankForXp(one.xp))
    }
}
