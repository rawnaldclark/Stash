package com.stash.feature.community

import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.community.CommunityRepository
import com.stash.core.data.community.CommunityResult
import com.stash.core.data.community.communityMessage
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.share.SharedMixDocument
import com.stash.core.model.community.CommunityPost
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** A playlist or mix post as the shared-mix document that Play and Save a copy already take. */
internal fun CommunityPost.toDocument() = SharedMixDocument(name = title, sharedBy = name, covers = covers, tracks = tracks)

/** One post (spec 2026-09-26 §3 The post screen). */
@HiltViewModel
class CommunityPostViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: CommunityRepository,
    private val musicRepository: MusicRepository,
    private val postPlayer: CommunityPostPlayer,
    private val ytMusicApiClient: com.stash.data.ytmusic.YTMusicApiClient,
    listenTracker: CommunityListenTracker,
) : ViewModel() {
    private val postId: String = checkNotNull(savedStateHandle.get<String>("postId"))

    sealed interface UiState {
        data object Loading : UiState
        /** Taken down, removed, expired or hidden (spec §3). */
        data object Gone : UiState
        /** [message] says why: offline, rate limited (spec §4). */
        data class Failed(val message: String) : UiState
        /** [voteNote]: why a vote didn't go (a dimmed arrow was tapped, the Worker wants a listen, or it couldn't go yet). */
        data class Loaded(
            val post: CommunityPost,
            val busy: Boolean = false,
            val liked: Boolean = false,
            val message: String? = null,
            val voteNote: VoteNote? = null,
        ) : UiState
    }

    private val _state = MutableStateFlow<UiState>(UiState.Loading)
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** A song post's "More from Community": the top posts other than this one (empty until loaded, or for a playlist). */
    private val _related = MutableStateFlow<List<CommunityPost>>(emptyList())
    val related: StateFlow<List<CommunityPost>> = _related.asStateFlow()

    /** True while the song's artist is being looked up for its artist page. */
    private val _openingArtist = MutableStateFlow(false)
    val openingArtist: StateFlow<Boolean> = _openingArtist.asStateFlow()

    /** How far the post is into the 30 s that let you vote on it ([CommunityListenTracker.listened]). */
    val listened: StateFlow<Map<String, CommunityListenTracker.Listened>> = listenTracker.listened

    /** The vote last asked for while a request is out, or null (main thread only). */
    private var pending: Int? = null

    /** The posts heard on this phone ([CommunityRepository.heardIds]). */
    private var heardHere: Set<String> = emptySet()

    /** The listening-history check running now, if any ([heardInHistory]): the page opening and a tap share it. */
    private var historyCheck: Deferred<Boolean>? = null

    /** A tap on a dimmed arrow is waiting for that check (main thread only). */
    private var tapChecking = false

    init {
        // The 30 s running out while the page is open wakes the pill there and then.
        viewModelScope.launch {
            repository.heardIds.collect { ids ->
                heardHere = ids
                update { it.copy(post = it.post.heardFrom(ids)) }
            }
        }
        load()
    }

    fun load() {
        _state.value = UiState.Loading
        viewModelScope.launch {
            _state.value = when (val r = repository.open(postId)) {
                is CommunityResult.Ok -> UiState.Loaded(r.value.heardFrom(heardHere), liked = likedAlready(r.value)).also { loadRelated(it.post) }
                is CommunityResult.Rejected -> if (r.code == "gone") UiState.Gone else UiState.Failed(communityMessage(r))
                is CommunityResult.Failed -> UiState.Failed(communityMessage(r))
            }
            // One of its songs played anywhere since it went up: the pill is awake when the page opens, before any tap.
            (_state.value as? UiState.Loaded)?.post?.takeIf { !it.mine && !it.heard }?.let(::heardInHistory)
        }
    }

    /**
     * Whether one of [post]'s songs was played anywhere in Stash since it went up ([CommunityRepository.heardFromHistory]:
     * found, it saves the post's heard mark). Found, the page's post is heard at once. The opened post carries its songs,
     * so this sends nothing. One check at a time: a tap while the page's own check runs waits for it.
     */
    private fun heardInHistory(post: CommunityPost): Deferred<Boolean> =
        historyCheck?.takeIf { it.isActive } ?: viewModelScope.async {
            repository.heardFromHistory(post).also { found -> if (found) update { it.copy(post = it.post.copy(heard = true)) } }
        }.also { historyCheck = it }

    /**
     * Plays the frozen songs, as a shared mix's Play does; a song plays and then a radio grows from it
     * ([CommunityPostPlayer]).
     */
    fun play() = withPost("play this") { post ->
        // As SharedTrackViewModel.play: the row says whether the song is liked here.
        postPlayer.play(post, shuffle = false, heard = { heardNow(post) }) { row -> update { it.copy(liked = row.stashLikedAt != null) } }
    }

    /** A playlist or mix post's songs in a random order. */
    fun shuffle() = withPost("shuffle this") { post -> postPlayer.play(post, shuffle = true, heard = { heardNow(post) }) }

    private fun heardNow(post: CommunityPost): Boolean = (_state.value as? UiState.Loaded)?.post?.heard ?: post.heard

    /**
     * The song's artist page. A post stores the artist's name only, so it's looked up first (as Now
     * Playing's tap-to-artist does); [onResolved] gets the artist, or a message says it wasn't found.
     */
    fun openArtist(onResolved: (id: String, name: String, avatarUrl: String?) -> Unit) {
        val post = (_state.value as? UiState.Loaded)?.post ?: return
        val name = (post.track?.artist ?: post.artist)?.split(",")?.firstOrNull()?.trim().orEmpty()
        if (name.isBlank() || _openingArtist.value) return
        _openingArtist.value = true
        viewModelScope.launch {
            try {
                val artist = ytMusicApiClient.resolveArtist(name)
                if (artist != null) onResolved(artist.id, artist.name, artist.avatarUrl)
                else update { it.copy(message = "Couldn't find $name") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "artist lookup failed", e)
                update { it.copy(message = "Couldn't open $name. Try again.") }
            } finally {
                _openingArtist.value = false
            }
        }
    }

    /** A song post's "More from Community": Home's list when it's loaded, else one small feed read. */
    private fun loadRelated(post: CommunityPost) {
        if (post.kind != "song") return
        viewModelScope.launch {
            val posts = repository.lastHome
                ?: (repository.feed(CommunityRepository.HOME_SIZE + 1) as? CommunityResult.Ok)?.value
                ?: return@launch
            _related.value = posts.filter { it.id != post.id }.take(RELATED_POSTS)
        }
    }

    fun saveCopy(onSaved: (Long) -> Unit) = withPost("save a copy") { post -> onSaved(postPlayer.saveCopy(post)) }

    fun like() = withPost("like this song") { post ->
        if (postPlayer.like(post)) update { it.copy(liked = true) }
    }

    /**
     * Not on your own post. One request is out at a time; a tap meanwhile is sent after it (as in CommunityViewModel).
     * Not heard yet: no vote, only the note saying why (taking a vote back is always allowed), unless one of its songs
     * turns out to be in this phone's listening history ([heardInHistory]): then it's heard, and the vote goes.
     */
    fun vote(tapped: Int) {
        val s = _state.value as? UiState.Loaded ?: return
        if (s.post.mine) return
        if (s.post.needsListen(tapped)) {
            listenFirst(s.post) { vote(tapped) }
            return
        }
        val value = s.post.nextVote(tapped)
        update { it.copy(post = it.post.withVote(value)) }
        val first = pending == null
        pending = value
        if (!first) return // the request that's out sends this when it's back
        viewModelScope.launch {
            var confirmed = s.post.myVote
            try {
                while (true) {
                    val sent = pending ?: return@launch
                    val r = repository.vote(postId, sent)
                    if (r !is CommunityResult.Ok) {
                        // The Worker has no listen on record: the pill dims again, and the note says why. Or the listen
                        // couldn't reach it yet: the vote wasn't sent, the pill stays awake, and the note says try again.
                        when (val note = voteNoteFor(r)) {
                            VoteNote.LISTEN_FIRST ->
                                update { it.copy(post = it.post.withVote(confirmed).copy(heard = false), voteNote = note) }
                            VoteNote.TRY_AGAIN -> update { it.copy(post = it.post.withVote(confirmed), voteNote = note) }
                            null -> update { it.copy(post = it.post.withVote(confirmed), message = communityMessage(r)) }
                        }
                        return@launch
                    }
                    confirmed = r.value.myVote
                    if (pending == sent) {
                        update { it.copy(post = it.post.copy(up = r.value.up, down = r.value.down, myVote = r.value.myVote)) }
                        return@launch
                    }
                }
            } finally {
                pending = null
            }
        }
    }

    /** The votes of a post not heard yet were tapped (they show no arrows): wakes the pill, or says to play it first. */
    fun wake() {
        val post = (_state.value as? UiState.Loaded)?.post ?: return
        if (!post.mine && !post.heard) listenFirst(post) {}
    }

    /** Runs [then] once the post turns out to be heard; else the note says to play it first. One check at a time. */
    private fun listenFirst(post: CommunityPost, then: () -> Unit) {
        if (tapChecking) return
        tapChecking = true
        viewModelScope.launch {
            val heard = try { heardInHistory(post).await() } finally { tapChecking = false }
            if (!heard) {
                update { it.copy(voteNote = VoteNote.LISTEN_FIRST) }
                return@launch
            }
            update { it.copy(post = it.post.copy(heard = true)) }
            then()
        }
    }

    fun takeDown(onDone: () -> Unit) = withPost("take this post down") { _ ->
        when (val r = repository.takeDown(postId)) {
            is CommunityResult.Ok -> onDone()
            else -> update { it.copy(message = communityMessage(r)) }
        }
    }

    fun messageShown() = update { it.copy(message = null) }

    fun voteNoteShown() = update { it.copy(voteNote = null) }

    /** Is the posted song already liked here: a read-only lookup, so opening a post never adds a row. */
    private suspend fun likedAlready(post: CommunityPost): Boolean {
        val yt = post.track?.youtubeId ?: return false
        return try { musicRepository.observeTrackByYoutubeId(yt).first()?.stashLikedAt != null }
        catch (e: CancellationException) { throw e } catch (e: Exception) { false }
    }

    /** Runs one action on the loaded post; a failure (DB, IO) becomes "Couldn't [action]. Try again.", never a crash. */
    private fun withPost(action: String, block: suspend (CommunityPost) -> Unit) {
        val s = _state.value as? UiState.Loaded ?: return
        if (s.busy) return
        _state.value = s.copy(busy = true, message = null)
        viewModelScope.launch {
            try {
                block(s.post)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "$action failed", e)
                update { it.copy(message = "Couldn't $action. Try again.") }
            } finally {
                update { it.copy(busy = false) }
            }
        }
    }

    private fun update(change: (UiState.Loaded) -> UiState.Loaded) {
        (_state.value as? UiState.Loaded)?.let { _state.value = change(it) }
    }

    private companion object {
        const val TAG = "CommunityPostVM"
        const val RELATED_POSTS = 5
    }
}
