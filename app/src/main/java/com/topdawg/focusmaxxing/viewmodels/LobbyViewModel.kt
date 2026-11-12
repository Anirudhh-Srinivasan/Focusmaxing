package com.topdawg.focusmaxxing.viewmodels

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.topdawg.focusmaxxing.data.*
import com.topdawg.focusmaxxing.solo.*
import com.topdawg.focusmaxxing.solo.ai.RecallAiService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class LobbyUiState(val room: Room? = null, val loading: Boolean = false, val error: String? = null, val material: SoloMaterial? = null)
class LobbyViewModel(
    private val auth: AuthRepository,
    private val users: UserRepository,
    private val repository: RoomRepository,
    private val files: SoloMaterialFiles? = null,
    private val recall: RecallAiService? = null,
    private val ranked: RankedBackend? = null
) : ViewModel() {
    private val uid = auth.currentUserId
    private val _uiState = MutableStateFlow(LobbyUiState())
    val uiState = _uiState.asStateFlow()
    val currentUserId get() = uid
    val isGuest get() = auth.isGuest
    private var roomJob: Job? = null
    private var actionJob: Job? = null
    private var uploadedTopic: String? = null
    fun validateRoomCode(code: String) = code.matches(Regex("^[A-Z0-9]{6}$"))
    fun createRoom(name: String, isPublic: Boolean, onCreated: (String) -> Unit) = action { onCreated(repository.createRoom(name, isPublic).code) }
    fun joinRoom(code: String, onJoined: (String) -> Unit) = action { onJoined(repository.joinRoom(code).code) }
    fun observeRoom(code: String) {
        roomJob?.cancel()
        roomJob = viewModelScope.launch {
            _uiState.value = LobbyUiState(loading = true)
            try { repository.observeRoom(code).collect {
                checkOwner()
                _uiState.value = _uiState.value.copy(room = it, loading = actionJob?.isActive == true, error = if (it == null) "This room is no longer available." else _uiState.value.error)
            } } catch (e: CancellationException) { throw e }
            catch (e: Exception) { reportError(e.message ?: "Could not load this room.") }
        }
    }
    fun stopObserving() { roomJob?.cancel(); roomJob = null }
    fun pickMaterial(uri: Uri) = action {
        val material = withContext(Dispatchers.IO) { requireNotNull(files).import(uri) }
        checkOwner(); uploadedTopic = null
        _uiState.value = _uiState.value.copy(material = material)
    }
    fun startBattle(topic: String, durationMinutes: Int, startPage: Int) = action {
        val room = _uiState.value.room ?: error("Room unavailable.")
        require(room.hostId == uid && room.status == "waiting") { "Only the waiting-room host can start." }
        require(!auth.isGuest) { "Upgrade your account to play ranked." }
        require(room.players.size in 2..3) { "Ranked battles need 2–3 non-guest players." }
        require(topic.isNotBlank()) { "Enter a topic." }
        require(durationMinutes in listOf(25, 45, 60, 90)) { "Choose a ranked battle duration." }
        val selected = _uiState.value.material ?: error("Choose the shared PDF or TXT first.")
        val material = if (selected.backendMaterialId != null && uploadedTopic == topic.trim()) selected
            else requireNotNull(recall).ingest(selected, topic.trim())
        checkOwner()
        uploadedTopic = topic.trim()
        _uiState.value = _uiState.value.copy(material = material)
        require(startPage in 1..material.pageCount) { "Enter a valid start page." }
        requireNotNull(ranked) { "Ranked battles are unavailable in demo mode." }
            .startRoom(room.code, requireNotNull(material.backendMaterialId), topic.trim(), durationMinutes * 60, startPage)
        // Navigation follows the Firestore studying snapshot, never optimistic client state.
    }
    fun leaveRoom(code: String, onLeft: () -> Unit) = action { repository.leaveRoom(code); stopObserving(); onLeft() }
    fun refreshBattle(code: String) = action { requireNotNull(ranked) { "Ranked battles are unavailable in demo mode." }.settleRoom(code) }
    fun clearError() { _uiState.value = _uiState.value.copy(error = null) }
    fun reportError(message: String) { _uiState.value = _uiState.value.copy(loading = false, error = message) }
    private fun checkOwner() { check(auth.currentUserId == uid) { "Your account changed. Please reopen the lobby." } }
    private fun action(block: suspend () -> Unit) {
        if (actionJob?.isActive == true) return
        _uiState.value = _uiState.value.copy(loading = true, error = null)
        actionJob = viewModelScope.launch {
            try { checkOwner(); block(); checkOwner(); _uiState.value = _uiState.value.copy(loading = false) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { reportError(e.message ?: "Please retry this action.") }
            finally { _uiState.value = _uiState.value.copy(loading = false) }
        }
    }
}
