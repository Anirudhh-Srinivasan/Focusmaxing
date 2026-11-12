package com.topdawg.focusmaxxing.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.topdawg.focusmaxxing.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class AuthDestination { LOADING, SIGN_IN, USERNAME, HOME }
data class AuthUiState(val destination: AuthDestination = AuthDestination.LOADING, val loading: Boolean = false, val error: String? = null, val profile: UserProfile? = null, val upgradeDone: Boolean = false)

class AuthViewModel(private val auth: AuthRepository, private val users: UserRepository) : ViewModel() {
    private val _uiState = MutableStateFlow(AuthUiState())
    val uiState = _uiState.asStateFlow()
    private var actionJob: Job? = null
    private var revision = 0L
    init { viewModelScope.launch { auth.authChanges.collectLatest { uid ->
        val visibleUid = _uiState.value.profile?.uid
        if (visibleUid != null && visibleUid != uid) _uiState.value = AuthUiState(destination = if (uid == null) AuthDestination.SIGN_IN else AuthDestination.LOADING)
        if (actionJob?.isActive != true) refresh()
    } } }

    private suspend fun refresh() {
        val version = revision
        val uid = auth.currentUserId
        if (uid == null) { _uiState.value = AuthUiState(destination = AuthDestination.SIGN_IN); return }
        try {
            val profile = if (auth.isGuest) users.ensureProfile(uid, true) else users.getProfile(uid)
            currentCoroutineContext().ensureActive()
            if (uid != auth.currentUserId || version != revision) return
            _uiState.value = AuthUiState(destination = if (profile?.username.isNullOrBlank()) AuthDestination.USERNAME else AuthDestination.HOME, profile = profile)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { if (uid == auth.currentUserId && version == revision) _uiState.value = AuthUiState(destination = AuthDestination.SIGN_IN, error = e.message ?: "Could not load your account.") }
    }
    fun signIn(email: String, password: String) = runAction {
        require(email.isNotBlank() && password.isNotBlank()) { "Enter your email and password." }
        auth.signInEmail(email, password); refresh()
    }
    fun register(email: String, password: String) = runAction {
        require(email.contains("@")) { "Enter a valid email address." }
        require(password.length >= 6) { "Password must be at least 6 characters." }
        auth.registerEmail(email, password); refresh()
    }
    fun signInGoogle(idToken: String) = runAction { auth.signInGoogle(idToken); refresh() }
    fun signInGuest() = runAction { auth.signInGuest(); refresh() }
    fun saveUsername(username: String) = runAction {
        val uid = auth.currentUserId ?: error("Please sign in again.")
        val profile = users.claimUsername(uid, username.trim())
        check(uid == auth.currentUserId) { "Your account changed. Please retry." }
        _uiState.value = AuthUiState(destination = AuthDestination.HOME, profile = profile)
    }
    fun upgradeEmail(email: String, password: String) = runAction {
        require(email.contains("@") && password.length >= 6) { "Enter a valid email and a password of at least 6 characters." }
        upgrade { auth.linkEmail(email, password) }
    }
    fun upgradeGoogle(idToken: String) = runAction { upgrade { auth.linkGoogle(idToken) } }
    private suspend fun upgrade(link: suspend () -> Unit) {
        val uid = auth.currentUserId ?: error("Please sign in again.")
        // A linked credential may have succeeded while the profile update failed. Retry that update.
        if (auth.isGuest) link()
        auth.refreshIdToken()
        check(auth.currentUserId == uid && !auth.isGuest) { "Account linking did not complete. Please retry." }
        users.setGuestStatus(uid, false)
        check(auth.currentUserId == uid) { "Your account changed. Please retry." }
        _uiState.value = _uiState.value.copy(profile = _uiState.value.profile?.copy(isGuest = false), upgradeDone = true)
    }
    fun signOut() = runAction { auth.signOut(); _uiState.value = AuthUiState(destination = AuthDestination.SIGN_IN) }
    fun clearError() { _uiState.value = _uiState.value.copy(error = null) }
    fun reportError(message: String) { _uiState.value = _uiState.value.copy(loading = false, error = message) }
    private fun runAction(block: suspend () -> Unit) {
        if (actionJob?.isActive == true) return
        revision++
        _uiState.value = _uiState.value.copy(loading = true, error = null)
        actionJob = viewModelScope.launch {
            try { block(); _uiState.value = _uiState.value.copy(loading = false) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { reportError(e.message ?: "Something went wrong. Please try again.") }
            finally { _uiState.value = _uiState.value.copy(loading = false) }
        }
    }
}
