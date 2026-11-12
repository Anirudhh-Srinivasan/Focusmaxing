package com.topdawg.focusmaxxing.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.topdawg.focusmaxxing.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.Locale

data class FriendsUiState(
    val me: UserProfile? = null, val meLoading: Boolean = true,
    val friends: List<UserProfile> = emptyList(), val requests: List<FriendRequest> = emptyList(),
    val friendsLoading: Boolean = true, val requestsLoading: Boolean = true,
    val selectedProfile: UserProfile? = null, val loading: Boolean = false,
    val error: String? = null, val message: String? = null
)
class FriendsViewModel(private val auth: AuthRepository, private val users: UserRepository, private val repo: FriendRepository) : ViewModel() {
    private val uid = auth.currentUserId
    private val _uiState = MutableStateFlow(FriendsUiState())
    val uiState = _uiState.asStateFlow()
    val isGuest get() = auth.isGuest
    private val observers = mutableListOf<Job>()
    private var actionJob: Job? = null
    init { retry() }
    fun retry() {
        observers.forEach(Job::cancel); observers.clear()
        _uiState.value = _uiState.value.copy(meLoading = true, friendsLoading = true, requestsLoading = true, error = null)
        if (uid == null) { fail(IllegalStateException("Please sign in again.")); return }
        observers += viewModelScope.launch {
            try { users.observeProfile(uid).collect { checkOwner(); _uiState.value = _uiState.value.copy(me = it, meLoading = false) } }
            catch (e: CancellationException) { throw e } catch (e: Exception) { fail(e) }
        }
        observers += viewModelScope.launch {
            try { repo.observeFriends().collect { checkOwner(); _uiState.value = _uiState.value.copy(friends = it, friendsLoading = false) } }
            catch (e: CancellationException) { throw e } catch (e: Exception) { fail(e) }
        }
        observers += viewModelScope.launch {
            try { repo.observeRequests().collect { checkOwner(); _uiState.value = _uiState.value.copy(requests = it, requestsLoading = false) } }
            catch (e: CancellationException) { throw e } catch (e: Exception) { fail(e) }
        }
    }
    fun search(username: String) = action {
        val profile = users.searchUsername(username.trim().lowercase(Locale.ROOT)) ?: error("No user found with that username.")
        checkOwner(); _uiState.value = _uiState.value.copy(selectedProfile = profile)
    }
    fun openProfile(profile: UserProfile) { _uiState.value = _uiState.value.copy(selectedProfile = profile, error = null) }
    fun closeProfile() { _uiState.value = _uiState.value.copy(selectedProfile = null) }
    fun sendRequest(username: String) = action { repo.sendRequest(username); _uiState.value = _uiState.value.copy(message = "Friend request sent.", selectedProfile = null) }
    fun respond(id: String, accept: Boolean) = action { repo.respond(id, accept) }
    fun removeFriend(friendUid: String) = action { repo.removeFriend(friendUid); _uiState.value = _uiState.value.copy(selectedProfile = null, message = "Friend removed.") }
    fun clearError() { _uiState.value = _uiState.value.copy(error = null, message = null) }
    private fun checkOwner() { check(auth.currentUserId == uid) { "Your account changed. Reopen Friends." } }
    private fun action(block: suspend () -> Unit) {
        if (actionJob?.isActive == true) return
        _uiState.value = _uiState.value.copy(loading = true, error = null, message = null)
        actionJob = viewModelScope.launch {
            try { checkOwner(); block(); checkOwner(); _uiState.value = _uiState.value.copy(loading = false) }
            catch (e: CancellationException) { throw e } catch (e: Exception) { fail(e) }
            finally { _uiState.value = _uiState.value.copy(loading = false) }
        }
    }
    private fun fail(e: Exception) { _uiState.value = _uiState.value.copy(loading = false, meLoading = false, friendsLoading = false, requestsLoading = false, error = e.message ?: "Could not load friends. Please retry.") }
}

fun friendsLeaderboard(me: UserProfile?, friends: List<UserProfile>): List<UserProfile> =
    (listOfNotNull(me) + friends).distinctBy { it.uid }
        .sortedWith(compareByDescending<UserProfile> { it.xp }.thenBy { it.username }.thenBy { it.uid })
