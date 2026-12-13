package com.stash.core.data.community

import android.util.Log
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.mapper.toDomain
import com.stash.core.data.prefs.HomeSectionsPreference
import com.stash.core.data.share.SharePreference
import com.stash.core.data.share.SharedMixRepository
import com.stash.core.data.share.cut
import com.stash.core.data.share.withinLimits
import com.stash.core.model.PlaylistType
import com.stash.core.model.Track
import com.stash.core.model.community.CommunityMe
import com.stash.core.model.community.CommunityPost
import com.stash.core.model.community.PostTarget
import com.stash.core.model.share.SharedTrack
import com.stash.core.model.share.toSharedTrackWithArt
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/** What posting would send, or why it can't be posted (spec 2026-09-26 §3 Posting). */
sealed interface Draft {
    /** [kind] is "playlist", "mix" or "song"; [covers] are the playlist's, or the song's art; a song has one track. */
    data class Ready(val kind: String, val title: String, val covers: List<String>, val tracks: List<SharedTrack>) : Draft

    data class Problem(val message: String) : Draft
}

/**
 * Stash Community (spec 2026-09-26 §3): the lists, votes, take-downs, and building and sending a post.
 * The network calls return a [CommunityResult] and never throw; [draft], [post] and [recentSongs] can throw
 * on a database or DataStore failure.
 * While Community is off, the network calls send nothing and change nothing: each returns `Rejected("off")`.
 */
@Singleton
class CommunityRepository @Inject constructor(
    private val api: CommunityApiClient,
    private val keys: CommunityKeyStore,
    private val sharedMixRepository: SharedMixRepository,
    private val playlistDao: PlaylistDao,
    private val trackDao: TrackDao,
    private val sharePreference: SharePreference,
    private val homeSections: HomeSectionsPreference,
    private val heard: CommunityHeard,
    private val history: CommunityListenHistory,
) {
    /** Home's last loaded list, shown at once on the next Home open while it reloads. */
    @Volatile var lastHome: List<CommunityPost>? = null

    private val _revision = MutableStateFlow(0)

    /** Goes up after a post or a take-down, so lists on screen reload. */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    /** When this phone last sent a vote. Home reloads on its next showing after one (CommunityViewModel.onShown). */
    @Volatile var lastVoteAt: Long = 0L
        private set

    /**
     * The posts this phone has heard (played 30 s from the post, or one of its songs found in the listening history:
     * [heardFromHistory]), by id: its own marks, set before the server knows.
     */
    val heardIds: Flow<Set<String>> get() = heard.ids

    /**
     * The ranked list. It carries the key only once this phone has one: reading never makes one. Heard marks still
     * waiting go again meanwhile ([CommunityHeard.retry]).
     */
    suspend fun feed(limit: Int): CommunityResult<List<CommunityPost>> = whileOn {
        heard.retry()
        api.feed(limit, keys.existingKey())
    }

    /** Your live posts, hidden ones included; none, without asking, before this phone has a key. */
    suspend fun mine(): CommunityResult<List<CommunityPost>> = whileOn {
        keys.existingKey()?.let { api.mine(it) } ?: CommunityResult.Ok(emptyList())
    }

    /**
     * The confirm sheet's limits. A phone with no key has posted nothing and can't be blocked, so it gets the
     * full limits without a request: opening the sheet never makes a key (the README says "the first time you
     * post or vote").
     */
    suspend fun me(): CommunityResult<CommunityMe> = whileOn {
        keys.existingKey()?.let { api.me(it) } ?: CommunityResult.Ok(CommunityMe(DAILY_POSTS, LIVE_POSTS, blocked = false))
    }

    suspend fun open(id: String): CommunityResult<CommunityPost> = whileOn {
        heard.retry()
        api.open(id, keys.existingKey())
    }

    /**
     * A ±1 sends the post's heard mark first if it's still waiting (a Worker that wants a listen before a vote must
     * have it). When it can't go for now (offline, a timeout, busy), the vote isn't sent either: [VOTE_NOT_NOW], and the
     * mark keeps waiting, since the listen is real. A Worker without the route yet can't want it: the vote goes. A `listen_first` answer forgets a mark the
     * Worker had taken (it really has no record); one it hadn't is kept, and that's [VOTE_NOT_NOW] too.
     */
    suspend fun vote(id: String, value: Int): CommunityResult<VoteCounts> = whileOn {
        // Before sending: a screen closed mid-vote cancels this call, maybe after the vote has landed.
        lastVoteAt = System.currentTimeMillis()
        val key = keys.key()
        if (value != 0 && !heard.beforeVote(id)) return@whileOn CommunityResult.Rejected(VOTE_NOT_NOW)
        val r = api.vote(id, value, key)
        if (r is CommunityResult.Rejected && r.code == LISTEN_FIRST && !heard.forget(id)) CommunityResult.Rejected(VOTE_NOT_NOW) else r
    }

    /**
     * Whether [post] counts as heard from this phone's listening history: a counted listen of one of its songs, played
     * anywhere in Stash, that started after the post went up ([CommunityListenHistory]). The 30 s from the post's own
     * Play is counted elsewhere (CommunityListenTracker); this finds the rest, such as the same song from the Library or a
     * listen a restart cut off from its post. When found, the post's heard mark is saved ([CommunityHeard.mark]), so the
     * pill wakes everywhere and the Worker gets the mark like any other.
     *
     * The songs: an opened post's own. A list carries none, so a song post is tried first by the title and artist the
     * list shows (no request), then opened; a playlist or mix is opened (one read of the Worker's budget, only when asked
     * here). Your own post is never checked. Never throws: a failure (offline, the database) is false.
     */
    suspend fun heardFromHistory(post: CommunityPost): Boolean = try {
        val found = !post.mine && (
            history.heardSince(songsOf(post), post.createdAt) ||
                (post.track == null && post.tracks.isEmpty() && history.heardSince(openedSongs(post.id), post.createdAt))
            )
        if (found) heard.mark(post.id)
        found
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "listening history not checked: ${e.javaClass.simpleName}")
        false
    }

    /** [post]'s songs as it carries them; a list's song post as the title and artist its row shows. */
    private fun songsOf(post: CommunityPost): List<SharedTrack> {
        post.track?.let { return listOf(it) }
        if (post.tracks.isNotEmpty()) return post.tracks
        val artist = post.artist?.takeIf { it.isNotBlank() }
        return if (post.kind == "song" && artist != null) listOf(SharedTrack(title = post.title, artist = artist)) else emptyList()
    }

    /** Post [id]'s songs, opened; none when it couldn't be opened. */
    private suspend fun openedSongs(id: String): List<SharedTrack> =
        (open(id) as? CommunityResult.Ok)?.value?.let { p -> p.track?.let(::listOf) ?: p.tracks }.orEmpty()

    /** A post that's already gone counts as taken down: it's what the person wanted (e.g. a retry after a lost 204). */
    suspend fun takeDown(id: String): CommunityResult<Unit> = whileOn {
        api.takeDown(id, keys.key())
            .let { if (it is CommunityResult.Rejected && it.code == "gone") CommunityResult.Ok(Unit) else it }
            .also { if (it is CommunityResult.Ok) _revision.update { n -> n + 1 } }
    }

    suspend fun displayName(): String? = sharePreference.displayName()

    /** The picker's recent songs: what this phone actually played, newest first. */
    suspend fun recentSongs(): List<Track> = trackDao.getRecentlyPlayed(RECENT_SONGS).map { it.toDomain() }

    suspend fun draft(target: PostTarget): Draft = when (target) {
        is PostTarget.Song -> {
            // The queue and Now Playing hold a copy rebuilt from the player, without ISRC or Spotify id and
            // sometimes with a local art path. Post the library row, as Share does (NowPlayingViewModel.onShareCurrent).
            val track = trackDao.getById(target.track.id)?.toDomain() ?: target.track
            val song = track.toSharedTrackWithArt().withinLimits()
            Draft.Ready("song", song.title.trim().cut(100), listOfNotNull(song.artUrl), listOf(song))
        }
        is PostTarget.Playlist -> playlistDraft(target.playlistId)
    }

    private suspend fun playlistDraft(playlistId: Long): Draft {
        val playlist = playlistDao.getById(playlistId) ?: return Draft.Problem("This playlist is empty.")
        // It maps every song and checks each art link, and the confirm sheet (PostComposerViewModel.open) calls
        // draft() from the main thread.
        val doc = withContext(Dispatchers.Default) {
            sharedMixRepository.buildDocument(playlistId, playlist.name, sharedBy = null, withArt = true)
        }
        return when {
            doc.tracks.isEmpty() -> Draft.Problem("This playlist is empty.")
            doc.tracks.size > MAX_POST_TRACKS -> Draft.Problem("Too many songs to post ($MAX_POST_TRACKS at most).")
            else -> Draft.Ready(
                kind = if (playlist.type in MIX_TYPES) "mix" else "playlist",
                title = doc.name.ifBlank { "Playlist" },
                covers = doc.covers,
                tracks = doc.tracks,
            )
        }
    }

    /** Sends [draft] under [name], cut to the Worker's 40 characters and remembered as "Show my name as". */
    suspend fun post(draft: Draft.Ready, name: String): CommunityResult<String> = whileOn {
        val poster = name.trim().cut(40)
        // The Worker refuses a blank name too, and saving "" would wipe the name mixes and Listen Together use.
        if (poster.isEmpty()) return@whileOn CommunityResult.Rejected("bad_request")
        sharePreference.setDisplayName(poster)
        val body = if (draft.kind == "song") NewPost.Body(track = draft.tracks.single())
        else NewPost.Body(covers = draft.covers, tracks = draft.tracks)
        api.create(NewPost(draft.kind, poster, draft.title, body), keys.key())
            .also { if (it is CommunityResult.Ok) _revision.update { n -> n + 1 } }
    }

    /** Community off: no request leaves the phone (spec §3), whichever screen asks. */
    private suspend fun <T> whileOn(call: suspend () -> CommunityResult<T>): CommunityResult<T> =
        if (homeSections.communityOn.first()) call() else CommunityResult.Rejected("off")

    companion object {
        private const val TAG = "CommunityRepository"

        /** A vote's answer when the Worker wants a listen first (contract 2026-11-03, `HEARD_REQUIRED`). */
        const val LISTEN_FIRST = "listen_first"

        /** Not from the Worker: the vote couldn't go right now, its post's listen kept for the next try ([vote]). */
        const val VOTE_NOT_NOW = "vote_not_now"
        const val HOME_SIZE = 5
        const val ALL_SIZE = 100
        private const val MAX_POST_TRACKS = 500
        /** The Worker's per-phone limits (DAILY_POSTS, LIVE_POSTS in infra/share-worker/src/community.js). */
        private const val DAILY_POSTS = 3
        private const val LIVE_POSTS = 20
        private const val RECENT_SONGS = 20
        /** Posted as "mix". The picker labels playlists from this too, so the label and the kind can't drift. */
        val MIX_TYPES = setOf(PlaylistType.DAILY_MIX, PlaylistType.STASH_MIX)
    }
}
