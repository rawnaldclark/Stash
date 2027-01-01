package com.stash.feature.community

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.community.CommunityRepository
import com.stash.core.data.community.CommunityResult
import com.stash.core.data.community.communityMessage
import com.stash.core.model.community.CommunityPost
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

/** [this] as if [value] were now this phone's vote: the optimistic change (spec 2026-09-26 §3 Votes). */
internal fun CommunityPost.withVote(value: Int): CommunityPost = copy(
    up = up - (if (myVote == 1) 1 else 0) + (if (value == 1) 1 else 0),
    down = down - (if (myVote == -1) 1 else 0) + (if (value == -1) 1 else 0),
    myVote = value,
)

/** Tapping ▲ (1) or ▼ (-1). Tapping your current vote again takes it back (0). */
internal fun CommunityPost.nextVote(tapped: Int): Int = if (myVote == tapped) 0 else tapped

/** A list of posts with optimistic votes: Home's section (HOME) and See all (ALL, MINE). */
@HiltViewModel
class CommunityViewModel @Inject constructor(
    private val repository: CommunityRepository,
    private val chartPlayer: CommunityChartPlayer,
) : ViewModel() {
    enum class Tab { HOME, ALL, MINE }

    /** [posts] is null until something loads; [failed] means nothing loaded and the last try failed (Retry). */
    data class UiState(
        val tab: Tab = Tab.HOME,
        val posts: List<CommunityPost>? = null,
        val failed: Boolean = false,
        val message: String? = null,
        /** Play all / Shuffle is opening the first posts; cleared once music starts. */
        val startingChart: Boolean = false,
        /** A pull-to-refresh is loading; cleared when the list it asked for answers, either way. */
        val refreshing: Boolean = false,
        /** Why a vote didn't go: a dimmed arrow was tapped, the Worker wants a listen, or the listen couldn't reach it yet. */
        val voteNote: VoteNote? = null,
    )

    private val _state = MutableStateFlow(UiState(posts = repository.lastHome))
    val state: StateFlow<UiState> = _state.asStateFlow()
    private var loading: Job? = null
    private var chart: Job? = null
    private var loadedAt = 0L

    /** Post id → the vote last asked for, while a request for that post is out (main thread only). */
    private val voting = mutableMapOf<String, Int>()

    /** The posts whose listening history a tap on a dimmed arrow is checking now (main thread only). */
    private val checking = mutableSetOf<String>()

    /** The posts heard on this phone ([CommunityRepository.heardIds]), laid over each list as it loads. */
    private var heardHere: Set<String> = emptySet()

    /** Test seam for the reload clock. */
    internal var clock: () -> Long = { System.currentTimeMillis() }

    init {
        // A post or a take-down (the posting sheet, a post screen) reloads whatever is on screen.
        viewModelScope.launch { repository.revision.drop(1).collect { show(_state.value.tab) } }
        // A post heard while its list is on screen (the 30 s ran out) wakes its pill there and then.
        viewModelScope.launch {
            repository.heardIds.collect { ids ->
                heardHere = ids
                patchAll { it.heardFrom(ids) }
            }
        }
    }

    /**
     * Home calls this each time the section appears. It reloads unless it loaded in the last 30 seconds and no
     * vote was sent since (See all and the post screen keep their own lists). A clock set back counts as stale.
     */
    fun onShown() {
        if ((clock() - loadedAt) !in 0..30_000 || repository.lastVoteAt > loadedAt) show(Tab.HOME)
    }

    /** Loads [tab]. The list on screen stays until the new one arrives, unless one is Mine and the other isn't. */
    fun show(tab: Tab) {
        _state.update { s ->
            val sameKind = (tab == Tab.MINE) == (s.tab == Tab.MINE)
            s.copy(tab = tab, posts = if (sameKind) s.posts else null, failed = false)
        }
        loading?.cancel()
        loading = viewModelScope.launch {
            // When it was asked, not answered: a vote made during a slow load then counts as newer.
            val asked = clock()
            val result = when (tab) {
                // Home reads the whole list too: its #1 is this week's top by votes (topChart), which the Worker's
                // first five ("hot": votes plus age) needn't hold.
                Tab.HOME -> repository.feed(CommunityRepository.ALL_SIZE)
                Tab.ALL -> repository.feed(CommunityRepository.ALL_SIZE)
                Tab.MINE -> repository.mine()
            }
            // A vote still on its way stays on its row, so its highlight doesn't flicker off and back on.
            val posts = (result as? CommunityResult.Ok)?.value?.map { p -> (voting[p.id]?.let { p.withVote(it) } ?: p).heardFrom(heardHere) }
            if (posts != null) {
                loadedAt = asked
                if (tab == Tab.HOME) repository.lastHome = posts
            }
            _state.update { s ->
                when {
                    s.tab != tab -> s
                    posts != null -> s.copy(posts = posts, failed = false, refreshing = false)
                    // A pulled refresh that failed over a list still on screen says so; a quiet reload (Home coming back) doesn't.
                    s.refreshing && s.posts != null -> s.copy(refreshing = false, message = communityMessage(result))
                    else -> s.copy(failed = s.posts == null, refreshing = false)
                }
            }
        }
    }

    /** Pull-to-refresh: reloads the list on screen, keeping it there until the new one arrives. */
    fun refresh() {
        _state.update { it.copy(refreshing = true) }
        show(_state.value.tab)
    }

    /**
     * Your own posts can't be voted on; one request per post is out at a time, and a tap meanwhile is sent after it.
     * A post not heard yet takes no vote, only the note saying why (taking a vote back is always allowed), unless its
     * song turns out to be in this phone's listening history ([listenFirst]).
     */
    fun vote(post: CommunityPost, tapped: Int) {
        if (post.mine) return
        if (post.needsListen(tapped)) {
            listenFirst(post, tapped)
            return
        }
        val value = post.nextVote(tapped)
        patch(post.id) { it.withVote(value) }
        if (voting.put(post.id, value) != null) return // the request that's out sends this when it's back
        viewModelScope.launch {
            var confirmed = post.myVote
            try {
                while (true) {
                    val sent = voting.getValue(post.id)
                    val r = repository.vote(post.id, sent)
                    if (r !is CommunityResult.Ok) {
                        // The Worker has no listen on record: the pill dims again, and the note says why. Or the listen
                        // couldn't reach it yet: the vote wasn't sent, the pill stays awake, and the note says try again.
                        val note = voteNoteFor(r)
                        patch(post.id) { p -> p.withVote(confirmed).let { if (note == VoteNote.LISTEN_FIRST) it.copy(heard = false) else it } }
                        _state.update { if (note != null) it.copy(voteNote = note) else it.copy(message = communityMessage(r)) }
                        if (r is CommunityResult.Rejected && r.code == "gone") show(_state.value.tab)
                        return@launch
                    }
                    confirmed = r.value.myVote
                    if (voting[post.id] == sent) {
                        patch(post.id) { it.copy(up = r.value.up, down = r.value.down, myVote = r.value.myVote) }
                        return@launch
                    }
                }
            } finally {
                voting.remove(post.id)
            }
        }
    }

    /** The votes of a post not heard yet were tapped (they show no arrows): wakes the pill, or says to play it first. */
    fun wake(post: CommunityPost) {
        if (!post.mine && !post.heard) listenFirst(post, tapped = 0)
    }

    /**
     * A dimmed arrow was tapped. When one of the post's songs was played anywhere in Stash since it went up, it counts
     * as heard after all ([CommunityRepository.heardFromHistory], which saves its mark): the pill wakes and the vote goes
     * as usual ([tapped] 0: only the pill wakes). Otherwise the note says to play it first. Another tap on the post while
     * it checks is dropped.
     */
    private fun listenFirst(post: CommunityPost, tapped: Int) {
        if (!checking.add(post.id)) return
        viewModelScope.launch {
            val heard = try { repository.heardFromHistory(post) } finally { checking.remove(post.id) }
            if (!heard) {
                _state.update { it.copy(voteNote = VoteNote.LISTEN_FIRST) }
                return@launch
            }
            patch(post.id) { it.copy(heard = true) }
            if (tapped == 0) return@launch
            vote((_state.value.posts?.firstOrNull { it.id == post.id } ?: post).copy(heard = true), tapped)
        }
    }

    /** Play all / Shuffle on Top: a taste of [posts], the chart in the order shown (see [CommunityChartPlayer]). */
    fun playChart(shuffle: Boolean, posts: List<CommunityPost>) {
        if (posts.isEmpty()) return
        if (chart?.isActive == true) return
        _state.update { it.copy(startingChart = true) }
        chart = viewModelScope.launch {
            val started = try {
                chartPlayer.play(posts, shuffle) { _state.update { it.copy(startingChart = false) } }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            _state.update {
                it.copy(startingChart = false, message = if (started) it.message else "Couldn't play Community right now. Try again.")
            }
        }
    }

    fun messageShown() = _state.update { it.copy(message = null) }

    fun voteNoteShown() = _state.update { it.copy(voteNote = null) }

    private fun patch(id: String, change: (CommunityPost) -> CommunityPost) = patchAll { p -> if (p.id == id) change(p) else p }

    private fun patchAll(change: (CommunityPost) -> CommunityPost) {
        if (_state.value.posts == null) return
        val s = _state.updateAndGet { it.copy(posts = it.posts?.map(change)) }
        if (s.tab == Tab.HOME) repository.lastHome = s.posts
    }
}
