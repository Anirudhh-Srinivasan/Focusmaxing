package com.topdawg.focusmaxxing

import androidx.lifecycle.ViewModelStore
import com.topdawg.focusmaxxing.data.*
import com.topdawg.focusmaxxing.viewmodels.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MultiplayerViewModelTest {
    @get:Rule val main = MainDispatcherRule()
    @Test fun onlyCurrentHostCanStartAndOnePlayerCannotStart() = runTest(main.dispatcher) {
        val fake = FakeRepositories(); fake.signInEmail("host@example.com", "password")
        val host = fake.currentUserId!!; fake.claimUsername(host, "host")
        val room = fake.createRoom("Study", true)
        val vm = LobbyViewModel(fake, fake, fake)
        vm.observeRoom(room.code); runCurrent()
        vm.startBattle("Cells", 25, 1); runCurrent()
        assertTrue(vm.uiState.value.error!!.contains("2–3"))
        fake.signInEmail("member@example.com", "password"); fake.claimUsername(fake.currentUserId!!, "member"); fake.joinRoom(room.code)
        val memberVm = LobbyViewModel(fake, fake, fake); memberVm.observeRoom(room.code); runCurrent()
        memberVm.startBattle("Cells", 25, 1); runCurrent()
        assertTrue(memberVm.uiState.value.error!!.contains("host"))
        ViewModelStore().apply { put("host", vm); put("member", memberVm); clear() }
    }
    @Test fun cancelledRoomObservationDoesNotBecomeAnError() = runTest(main.dispatcher) {
        val fake = FakeRepositories(); fake.signInEmail("host@example.com", "password")
        val repo = object : RoomRepository by fake {
            override fun observeRoom(code: String): Flow<Room?> = flow { awaitCancellation() }
        }
        val vm = LobbyViewModel(fake, fake, repo)
        vm.observeRoom("ABC123"); runCurrent(); vm.stopObserving(); runCurrent()
        assertNull(vm.uiState.value.error)
        ViewModelStore().apply { put("vm", vm); clear() }
    }
    @Test fun friendsLoadingWaitsForEachIndependentFeedAndActionsAreSerialized() = runTest(main.dispatcher) {
        val fake = FakeRepositories(); fake.signInEmail("reader@example.com", "password"); fake.claimUsername(fake.currentUserId!!, "reader")
        val friends = MutableSharedFlow<List<UserProfile>>()
        val requests = MutableSharedFlow<List<FriendRequest>>()
        val gate = CompletableDeferred<Unit>(); var sends = 0
        val repo = object : FriendRepository by fake {
            override fun observeFriends() = friends
            override fun observeRequests() = requests
            override suspend fun sendRequest(username: String) { sends++; gate.await() }
        }
        val vm = FriendsViewModel(fake, fake, repo); runCurrent()
        assertTrue(vm.uiState.value.friendsLoading); assertTrue(vm.uiState.value.requestsLoading)
        friends.emit(emptyList()); runCurrent()
        assertFalse(vm.uiState.value.friendsLoading); assertTrue(vm.uiState.value.requestsLoading)
        requests.emit(emptyList()); runCurrent(); assertFalse(vm.uiState.value.requestsLoading)
        vm.sendRequest("target"); vm.sendRequest("target"); runCurrent(); assertEquals(1, sends)
        gate.complete(Unit); runCurrent(); assertFalse(vm.uiState.value.loading)
        ViewModelStore().apply { put("vm", vm); clear() }
    }
}
