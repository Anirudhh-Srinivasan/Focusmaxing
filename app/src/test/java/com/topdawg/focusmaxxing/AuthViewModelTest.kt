package com.topdawg.focusmaxxing

import com.topdawg.focusmaxxing.data.*
import com.topdawg.focusmaxxing.viewmodels.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AuthViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun guestUpgradeRefreshesTokenBeforeProfileWriteAndClearsLoading() = runTest(main.dispatcher) {
        val fake = FakeRepositories()
        val uid = fake.signInGuest(); fake.ensureProfile(uid, true)
        val events = mutableListOf<String>()
        val auth = object : AuthRepository by fake {
            override suspend fun linkEmail(email: String, password: String) { events += "link"; fake.linkEmail(email, password) }
            override suspend fun refreshIdToken() { events += "token" }
        }
        val users = object : UserRepository by fake {
            override suspend fun setGuestStatus(uid: String, isGuest: Boolean) { events += "profile"; fake.setGuestStatus(uid, isGuest) }
        }
        val vm = AuthViewModel(auth, users); runCurrent()
        vm.upgradeEmail("player@example.com", "securepass"); runCurrent()
        assertEquals(listOf("link", "token", "profile"), events)
        assertTrue(vm.uiState.value.upgradeDone)
        assertFalse(vm.uiState.value.loading)
        assertFalse(vm.uiState.value.profile!!.isGuest)
        clear(vm)
    }

    @Test fun failedProfileUpdateRetriesWithoutRelinkingGuestCredential() = runTest(main.dispatcher) {
        val fake = FakeRepositories(); val uid = fake.signInGuest(); fake.ensureProfile(uid, true)
        var links = 0; var writes = 0
        val auth = object : AuthRepository by fake {
            override suspend fun linkGoogle(idToken: String) { links++; fake.linkGoogle(idToken) }
        }
        val users = object : UserRepository by fake {
            override suspend fun setGuestStatus(uid: String, isGuest: Boolean) {
                if (++writes == 1) throw IllegalStateException("Offline")
                fake.setGuestStatus(uid, isGuest)
            }
        }
        val vm = AuthViewModel(auth, users); runCurrent()
        vm.upgradeGoogle("token"); runCurrent()
        assertEquals("Offline", vm.uiState.value.error)
        vm.upgradeGoogle("token"); runCurrent()
        assertEquals(1, links); assertEquals(2, writes); assertTrue(vm.uiState.value.upgradeDone)
        clear(vm)
    }

    @Test fun duplicateSignInIsIgnoredAndCancelledActionDoesNotShowError() = runTest(main.dispatcher) {
        val fake = FakeRepositories()
        val wait = CompletableDeferred<Unit>(); var calls = 0
        val auth = object : AuthRepository by fake {
            override suspend fun signInEmail(email: String, password: String) { calls++; wait.await(); throw CancellationException("cancel") }
        }
        val vm = AuthViewModel(auth, fake); runCurrent()
        vm.signIn("a@b.com", "pass"); vm.signIn("a@b.com", "pass"); runCurrent()
        assertEquals(1, calls); assertTrue(vm.uiState.value.loading)
        wait.complete(Unit); runCurrent()
        assertNull(vm.uiState.value.error)
        assertFalse(vm.uiState.value.loading)
        clear(vm)
    }

    @Test fun accountSwitchImmediatelyHidesPreviousProfileWhileNewProfileLoads() = runTest(main.dispatcher) {
        val fake = FakeRepositories(); fake.signInEmail("first@example.com", "password"); fake.claimUsername(fake.currentUserId!!, "first")
        val gate = CompletableDeferred<Unit>()
        val users = object : UserRepository by fake {
            override suspend fun getProfile(uid: String): UserProfile? {
                if (uid.contains("second")) gate.await()
                return fake.getProfile(uid)
            }
        }
        val vm = AuthViewModel(fake, users); runCurrent(); assertEquals("first", vm.uiState.value.profile!!.username)
        fake.signInEmail("second@example.com", "password"); runCurrent()
        assertNull(vm.uiState.value.profile); assertEquals(AuthDestination.LOADING, vm.uiState.value.destination)
        gate.complete(Unit); runCurrent(); assertEquals(AuthDestination.USERNAME, vm.uiState.value.destination)
        clear(vm)
    }

    private fun clear(vm: androidx.lifecycle.ViewModel) { androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() } }
}
