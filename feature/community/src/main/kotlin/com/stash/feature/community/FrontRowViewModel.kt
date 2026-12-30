package com.stash.feature.community

import android.util.Log
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.community.CommunityRepository
import com.stash.core.data.community.CommunityResult
import com.stash.core.data.community.StationsRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.model.PlaybackSource
import com.stash.core.model.PlayerState
import com.stash.core.model.community.CommunityPost
import com.stash.core.model.community.Station
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * What Front row and the Community lists do with a post without opening its page: play it (and pause it again), keep it
 * (a song is liked, a playlist saved as a copy), and follow a station. The posts themselves, and voting, are
 * [CommunityViewModel]'s.
 */
@HiltViewModel
class FrontRowViewModel @Inject constructor(
    private val repository: CommunityRepository,
    private val stations: StationsRepository,
    private val postPlayer: CommunityPostPlayer,
    private val player: PlayerRepository,
    listenTracker: CommunityListenTracker,
) : ViewModel() {
    /** A line this says in the app's words. */
    enum class Note(@param:StringRes val text: Int) {
        GONE(R.string.community_post_gone),
        PLAY_FAILED(R.string.community_play_failed),
        SAVED(R.string.community_saved_to_library),
        LIKED(R.string.community_added_to_liked),
        SAVE_FAILED(R.string.community_save_failed),
        FOLLOW_FAILED(R.string.community_follow_failed),
    }

    data class UiState(
        /** The post being opened to play: its button shows progress, and other plays wait. */
        val starting: String? = null,
        /** The post whose songs the player has, and whether they play right now. */
        val current: String? = null,
        val playing: Boolean = false,
        /** The posts being kept now, and those kept since this list was opened. */
        val saving: Set<String> = emptySet(),
        val saved: Set<String> = emptySet(),
        val note: Note? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** How far each post is into the 30 s that let you vote on it ([CommunityListenTracker.listened]). */
    val listened: StateFlow<Map<String, CommunityListenTracker.Listened>> = listenTracker.listened

    /** The post last played from here and its songs: a song post goes on under a radio's name, and is still that post. */
    private var started: Pair<String, Set<Long>>? = null

    /** The stations a follow is on its way for: another tap waits. Main thread only. */
    private val following = mutableSetOf<String>()

    init {
        viewModelScope.launch {
            // Meant to play counts as playing: while a song buffers the button still pauses it.
            player.playerState.map { nowOn(it) to (it.isPlaying || it.playWhenReady) }.distinctUntilChanged().collect { (post, playing) ->
                _state.update { it.copy(current = post, playing = post != null && playing) }
            }
        }
    }

    /** The post the player is on, or null when what it has isn't a post's. */
    private fun nowOn(state: PlayerState): String? {
        val song = state.currentTrack?.id ?: return null
        (state.source as? PlaybackSource.Community)?.postId?.takeIf { it != CommunityListenTracker.CHART }?.let { return it }
        return started?.takeIf { (_, songs) -> song in songs }?.first
    }

    /** Play on a post: pauses it, or goes on with it, when it's the one the player is on. */
    fun playOrPause(post: CommunityPost) {
        val s = _state.value
        if (s.starting != null) return
        if (s.current == post.id) {
            viewModelScope.launch { if (s.playing) player.pause() else player.play() }
            return
        }
        _state.update { it.copy(starting = post.id) }
        viewModelScope.launch {
            val ok = withOpened(post, Note.PLAY_FAILED) { opened ->
                val songs = postPlayer.play(opened, shuffle = false, heard = { post.heard || opened.heard }) { row ->
                    // Before it plays, so the player's first state already reads as this post.
                    started = post.id to setOf(row.id)
                    if (row.stashLikedAt != null) _state.update { it.copy(saved = it.saved + post.id) }
                }
                songs.isNotEmpty()
            }
            _state.update { it.copy(starting = null, note = if (ok == false) Note.PLAY_FAILED else it.note) }
        }
    }

    /** Keeps [post]: a song goes to your Liked Songs, a playlist or mix becomes a playlist of yours. Once per post. */
    fun save(post: CommunityPost) {
        val s = _state.value
        if (post.id in s.saved || post.id in s.saving) return
        _state.update { it.copy(saving = it.saving + post.id) }
        viewModelScope.launch {
            val ok = withOpened(post, Note.SAVE_FAILED) { opened ->
                if (post.kind == "song") postPlayer.like(opened) else postPlayer.saveCopy(opened) > 0
            }
            _state.update {
                it.copy(
                    saving = it.saving - post.id,
                    saved = if (ok == true) it.saved + post.id else it.saved,
                    note = when (ok) {
                        true -> if (post.kind == "song") Note.LIKED else Note.SAVED
                        false -> Note.SAVE_FAILED
                        null -> it.note
                    },
                )
            }
        }
    }

    /** Follow [station], or stop following it. The lists reload on the change ([StationsRepository.revision]). */
    fun follow(station: Station) {
        if (station.mine || !following.add(station.id)) return
        viewModelScope.launch {
            val r = try { stations.follow(station.id, !station.following) } finally { following.remove(station.id) }
            if (r !is CommunityResult.Ok) _state.update { it.copy(note = Note.FOLLOW_FAILED) }
        }
    }

    fun noteShown() = _state.update { it.copy(note = null) }

    /**
     * Opens [post] (a list carries no songs) and runs [block] on it. Null when it couldn't be opened, with the note
     * already set; a failure of [block] (the database, the player) is false, never a crash.
     */
    private suspend fun withOpened(post: CommunityPost, failed: Note, block: suspend (CommunityPost) -> Boolean): Boolean? {
        val opened = when (val r = repository.open(post.id)) {
            is CommunityResult.Ok -> r.value
            else -> {
                val gone = (r as? CommunityResult.Rejected)?.code == "gone"
                _state.update { it.copy(note = if (gone) Note.GONE else failed) }
                return null
            }
        }
        return try {
            block(opened)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "${failed.name} for a post", e)
            false
        }
    }

    private companion object {
        const val TAG = "FrontRowVM"
    }
}
