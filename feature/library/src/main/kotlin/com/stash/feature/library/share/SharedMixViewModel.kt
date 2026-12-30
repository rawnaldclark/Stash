package com.stash.feature.library.share

import android.content.Context
import android.util.Log
import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.db.entity.SharedMixEntity
import com.stash.core.data.share.ShareResult
import com.stash.core.data.share.SharedMixDocument
import com.stash.core.data.share.SharedMixRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.model.PlaybackSource
import com.stash.core.model.share.ShareLinks
import com.stash.feature.library.R
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

sealed interface SharedMixUiState {
    data object Loading : SharedMixUiState
    data class Error(val message: String, val retryable: Boolean) : SharedMixUiState
    data class Loaded(
        val doc: SharedMixDocument,
        val followedPlaylistId: Long?,
        val isOwnMix: Boolean,
        val busy: Boolean = false,
        /** A short error from the last action (Play, Follow…), shown under the buttons. */
        val message: String? = null,
    ) : SharedMixUiState
}

/** The screen an incoming shared-mix link opens (spec §6). */
@HiltViewModel
class SharedMixViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: SharedMixRepository,
    private val playerRepository: PlayerRepository,
    @param:ApplicationContext private val context: Context,
) : ViewModel() {
    private val shareId: String = checkNotNull(savedStateHandle.get<String>("shareId"))
    private val _state = MutableStateFlow<SharedMixUiState>(SharedMixUiState.Loading)
    val state: StateFlow<SharedMixUiState> = _state

    init {
        load()
        // Live follow state: an Unfollow elsewhere (Library, the playlist screen) shows here too.
        viewModelScope.launch {
            repository.observeByShareId(shareId).collect { row ->
                (_state.value as? SharedMixUiState.Loaded)?.let { _state.value = it.withRow(row) }
            }
        }
    }

    private fun SharedMixUiState.Loaded.withRow(row: SharedMixEntity?) = copy(
        followedPlaylistId = row?.takeIf { it.role == SharedMixEntity.ROLE_FOLLOWER }?.playlistId,
        isOwnMix = row?.role == SharedMixEntity.ROLE_OWNER,
    )

    fun load() {
        _state.value = SharedMixUiState.Loading
        viewModelScope.launch {
            _state.value = try {
                when (val r = repository.fetch(shareId)) {
                    is ShareResult.Ok -> if (r.value.v > 1) SharedMixUiState.Error(context.getString(R.string.shared_mix_err_update_stash), false) else {
                        SharedMixUiState.Loaded(doc = r.value, followedPlaylistId = null, isOwnMix = false)
                            .withRow(repository.byShareId(shareId))
                    }
                    ShareResult.Gone -> SharedMixUiState.Error(context.getString(R.string.shared_mix_err_gone), false)
                    ShareResult.NotFound -> SharedMixUiState.Error(context.getString(R.string.shared_mix_err_not_found), false)
                    else -> SharedMixUiState.Error(context.getString(R.string.shared_mix_err_retry), true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "load ${ShareLinks.logId(shareId)} failed", e)
                SharedMixUiState.Error(context.getString(R.string.shared_mix_err_retry), true)
            }
        }
    }

    /** Runs one action on the loaded mix; a failure (DB, IO) becomes a message, never a crash. */
    private fun withLoaded(action: String, @StringRes errorRes: Int, block: suspend (SharedMixUiState.Loaded) -> Unit) {
        val s = _state.value as? SharedMixUiState.Loaded ?: return
        if (s.busy) return
        _state.value = s.copy(busy = true, message = null)
        viewModelScope.launch {
            try {
                block(s.copy(message = null))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "$action ${ShareLinks.logId(shareId)} failed", e)
                (_state.value as? SharedMixUiState.Loaded)?.let { _state.value = it.copy(message = context.getString(errorRes)) }
            } finally {
                (_state.value as? SharedMixUiState.Loaded)?.let { _state.value = it.copy(busy = false) }
            }
        }
    }

    fun play() = withLoaded("play", R.string.shared_mix_err_play) { s ->
        val tracks = repository.tracksFor(s.doc)
        if (tracks.isEmpty()) return@withLoaded
        val source = s.followedPlaylistId?.let { PlaybackSource.Playlist(it, s.doc.name) } ?: PlaybackSource.Unknown
        playerRepository.setQueue(tracks, 0, source)
    }

    fun follow(onFollowed: (Long) -> Unit) = withLoaded("follow", R.string.shared_mix_err_follow) { s ->
        val id = repository.follow(s.doc)
        _state.value = s.copy(followedPlaylistId = id)
        onFollowed(id)
    }

    fun saveCopy(onSaved: (Long) -> Unit) = withLoaded("save", R.string.shared_mix_err_save) { s -> onSaved(repository.saveCopy(s.doc)) }

    fun unfollow() = withLoaded("unfollow", R.string.shared_mix_err_unfollow) { s ->
        s.followedPlaylistId?.let { repository.unfollow(it) }
        _state.value = s.copy(followedPlaylistId = null)
    }

    private companion object {
        const val TAG = "SharedMixVM"
    }
}
