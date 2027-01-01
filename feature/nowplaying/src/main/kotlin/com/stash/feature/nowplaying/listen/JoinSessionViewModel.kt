package com.stash.feature.nowplaying.listen

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.listen.RoomApiClient
import com.stash.core.data.share.SharePreference
import com.stash.core.data.share.ShareResult
import com.stash.core.media.listen.ListenTogetherController
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.model.share.SharedTrack
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The Join screen for a `/l/{code}` link (spec §5–§6): preview first, so a full or ended room says so before connecting. */
@HiltViewModel
class JoinSessionViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val api: RoomApiClient,
    private val controller: ListenTogetherController,
    private val sharePreference: SharePreference,
) : ViewModel() {
    sealed interface UiState {
        data object Loading : UiState
        /** [station]: the room is that station's session (Sessions), which Join tunes in to. */
        data class Ready(val hostName: String?, val memberCount: Int, val track: SharedTrack?, val station: String? = null) : UiState
        data object Full : UiState
        data object Ended : UiState
        /** The server has no session with the typed code: a slip, or one that ended. It can't tell which. */
        data object NoSuchCode : UiState
        data object RateLimited : UiState
        data object Failed : UiState
    }

    /** ListenJoinRoute(code). Type-safe navigation stores it under the property name. */
    val code: String = savedStateHandle.get<String>("code").orEmpty()

    /** Whether the code may still be a slip: it was typed, and hasn't shown a session yet. */
    private var mayBeSlip: Boolean = savedStateHandle.get<Boolean>("typed") ?: false

    private val _state = MutableStateFlow<UiState>(UiState.Loading)
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** The session this phone is already in, if any: joining this one leaves it. */
    val current: StateFlow<ListenTogetherState> = controller.state

    var name by mutableStateOf("")
        private set

    /** Set on the first Join tap, so a double tap can't send two joins (or navigate twice). */
    var joining by mutableStateOf(false)
        private set

    init {
        load()
        viewModelScope.launch {
            val saved = sharePreference.displayName().orEmpty()
            if (name.isEmpty()) name = saved // never overwrite what the user already typed
        }
    }

    fun onNameChange(value: String) { name = value.take(40) }

    fun retry() = load()

    private fun load() {
        _state.value = UiState.Loading
        viewModelScope.launch {
            _state.value = when (val r = api.preview(code)) {
                is ShareResult.Ok -> {
                    mayBeSlip = false
                    if (r.value.full) UiState.Full else UiState.Ready(r.value.hostName, r.value.memberCount, r.value.track, r.value.station)
                }
                ShareResult.NotFound -> if (mayBeSlip) UiState.NoSuchCode else UiState.Ended
                ShareResult.Gone -> UiState.Ended
                is ShareResult.Failed -> if (r.message == ShareResult.Failed.RATE_LIMITED) UiState.RateLimited else UiState.Failed
                else -> UiState.Failed
            }
        }
    }

    /** Already in this very room (a second tap on the same invite): Join just opens it. */
    val alreadyHere: Boolean get() = (controller.state.value as? ListenTogetherState.InRoom)?.code == code

    fun join(onJoined: () -> Unit) {
        if (joining) return
        if (alreadyHere) return onJoined()
        joining = true
        viewModelScope.launch {
            sharePreference.setDisplayName(name)
            // A station's session lets in a listener by their Community key, not as a private room's guest. This
            // screen has just shown who sees their name, so the first tune-in's line doesn't ask again.
            val station = (_state.value as? UiState.Ready)?.station
            if (station != null) {
                sharePreference.setTuneInNameSeen()
                controller.send(ListenTogetherController.Command.TuneIn(code, station))
            } else {
                controller.send(ListenTogetherController.Command.Join(code))
            }
            // Stay here, the button showing progress, until the room lets us in. A join that fails ends
            // in Idle after Connecting (an Idle before that is just the old room closing): check the room
            // again so this screen says why (ended, full) instead of opening an empty Now Playing.
            var connecting = false
            val outcome = withTimeoutOrNull(JOIN_TIMEOUT_MS) {
                controller.state.first { s ->
                    if (s is ListenTogetherState.Connecting) connecting = true
                    (s is ListenTogetherState.InRoom && s.code == code) || (s is ListenTogetherState.Idle && connecting)
                }
            }
            if (outcome is ListenTogetherState.InRoom) {
                onJoined()
            } else {
                joining = false
                load()
            }
        }
    }

    private companion object {
        const val JOIN_TIMEOUT_MS = 20_000L
    }
}
