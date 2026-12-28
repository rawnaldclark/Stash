package com.stash.feature.library.mixbuilder

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.stash.core.data.db.dao.StashMixRecipeDao
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.sync.workers.StashDiscoveryWorker
import com.stash.core.data.sync.workers.StashMixRefreshWorker
import com.stash.core.media.PlayerRepository
import com.stash.core.model.PlaybackSource
import com.stash.core.model.Track
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The mix someone just made, followed until its songs are in: it starts playing with its first songs, and the ones found for it
 * join the queue as they come, for as long as the mix is what plays. It outlives the screen: made, then put in a pocket, the mix
 * keeps growing under what plays.
 *
 * It starts by itself only as the answer to "Make the mix" ([startsByItself]): when its songs are there at once, whatever is on;
 * when they have to be found first, within a minute and only if nothing is playing. Later than that it waits for its page's Play.
 */
@Singleton
class MixMaking @Inject constructor(
    private val recipeDao: StashMixRecipeDao,
    private val music: MusicRepository,
    private val player: PlayerRepository,
    private val works: MixWorks,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var following: Job? = null

    private val _made = MutableStateFlow<MadeMix?>(null)
    val made: StateFlow<MadeMix?> = _made.asStateFlow()

    /** The songs as the library has them, in the order they came. */
    private var tracks: List<Track> = emptyList()

    /** Whether it starts by itself is settled: it did, it won't, or its page's Play came first. */
    private var asked = false

    /** What plays is this mix as it was before it was changed: its old songs, which the page doesn't show and nothing joins. */
    private val asItWas = MutableStateFlow(false)

    private var madeAt = 0L

    /** It had no songs at first: they have to be found, or wait for a connection. */
    private var hadNone = false

    internal var now: () -> Long = { System.currentTimeMillis() }

    /** Something else was put on since: the queue is not this mix's any more, and nothing is added to it again. */
    private var letGo = false

    /** It has all its songs: what comes in later is a refresh of the mix, which is not for a queue that is playing. */
    private val whole = MutableStateFlow(false)

    /**
     * Follows the mix just saved. [play] puts it on with its first songs. [since]: for a mix that was changed, when it was last
     * refreshed, so the songs it had before are not taken for its new ones.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun follow(mix: MadeMix, play: Boolean = true, since: Long? = null) {
        following?.cancel()
        tracks = emptyList()
        asked = !play
        letGo = false
        asItWas.value = false
        madeAt = now()
        hadNone = false
        whole.value = false
        _made.value = mix
        following = scope.launch {
            launch {
                works.filling(mix.recipeId).collectLatest { now ->
                    // The last songs are linked a moment after the last work ends; and a new work can start right behind it.
                    if (now == Filling.Over) {
                        delay(SETTLED_MS)
                        whole.value = true
                    }
                    _made.update { it?.copy(done = now == Filling.Over, waits = now == Filling.Waiting) }
                }
            }
            launch {
                val playing = player.playerState.map { OnNow((it.source as? PlaybackSource.Playlist)?.playlistId, it.playWhenReady, it.currentTrack?.id, it.currentTrack?.title) }
                combine(playing, asItWas, ::Pair)
                    .distinctUntilChanged()
                    .collect { (on, old) ->
                        val (id, playing, _, title) = on
                        if (old && (id != _made.value?.playlistId || holdsOnlyIts(player.playerState.value.queue))) {
                            asItWas.value = false // something else is on, or the mix as it is now: put on in the library, say
                            return@collect // and this comes round again
                        }
                        _made.update { m ->
                            val mine = !old && m?.playlistId != null && id == m.playlistId
                            if (asked && m?.current == true && !mine) letGo = true
                            m?.copy(current = mine, playing = mine && playing, now = title.takeIf { mine })
                        }
                    }
            }
            // Its playlist is written before the refresh is marked. If that never comes, it is what it was.
            combine(recipeDao.observeAll(), whole) { all, over -> all.firstOrNull { it.id == mix.recipeId && (since == null || it.lastRefreshedAt != since || over) }?.playlistId }
                .filterNotNull().distinctUntilChanged()
                .flatMapLatest { id -> music.getTracksByPlaylist(id).map { id to it } }
                .catch { /* The library can't be followed: the mix is on Home and in the Library all the same. */ }
                .collect { (id, all) -> came(mix.recipeId, id, all, mix.name) }
        }
    }

    private suspend fun came(recipeId: Long, playlistId: Long, all: List<Track>, name: String) {
        // The listener's own songs can come last too: they take the places nothing was found for.
        val found = try {
            recipeDao.findsOf(recipeId).toHashSet()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptySet<Long>() // which ones are new can't be read: the songs show and play all the same
        }
        val now = all.associateBy { it.id }
        val before = tracks.mapTo(HashSet()) { it.id }
        val fresh = all.filter { it.id !in before }
        // A mix made offline is as long as it was asked to be already: what is found for it later takes places in it, and doesn't
        // make a queue that is playing any longer.
        val full = before.size >= (_made.value?.length ?: Int.MAX_VALUE)
        tracks = tracks.mapNotNull { now[it.id] } + fresh
        _made.update { m ->
            m?.copy(playlistId = playlistId, songs = tracks.map { MadeSong(it.id, it.title, it.artist, it.cover(), isNew = it.id in found) })
        }
        if (tracks.isEmpty()) {
            hadNone = true
            return
        }
        try {
            if (!asked) {
                asked = true
                if (startsByItself()) player.setQueue(tracks, 0, PlaybackSource.Playlist(playlistId, name)) else asItWas.value = plays(playlistId)
            } else if (fresh.isNotEmpty() && !asItWas.value && !letGo && !whole.value && !full && plays(playlistId)) {
                player.addToQueue(fresh)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // It can't be played right now (offline, say); the page's Play tries again.
        }
    }

    private fun holdsOnlyIts(queue: List<Track>): Boolean {
        val its = tracks.mapTo(HashSet()) { it.id }
        return queue.isNotEmpty() && queue.all { it.id in its }
    }

    private fun plays(playlistId: Long) = (player.playerState.value.source as? PlaybackSource.Playlist)?.playlistId == playlistId

    /**
     * Whether the mix starts now that it has its first songs. Someone who presses "Make the mix" wants to hear it, so songs that are
     * there at once play, over another song too. Songs that had to be found come when they come: they never take over from what is
     * playing, and after [PATIENCE_MS] (a long search, a flight in airplane mode) a phone doesn't start to play out of nowhere.
     */
    private fun startsByItself(): Boolean {
        val since = now() - madeAt
        if (!hadNone && since < AT_ONCE_MS) return true
        val on = player.playerState.value
        return since < PATIENCE_MS && !on.playWhenReady && !on.isPlaying && !on.isBuffering
    }

    /** The page's Play: on with the mix, or a pause and on again. */
    suspend fun playOrPause() {
        val m = _made.value ?: return
        when {
            m.current && m.playing -> player.pause()
            m.current -> player.play()
            else -> put(tracks)
        }
    }

    suspend fun shuffle() = put(tracks.shuffled())

    /** Plays from [songId] on. */
    suspend fun playFrom(songId: Long) = put(tracks, tracks.indexOfFirst { it.id == songId }.coerceAtLeast(0))

    private suspend fun put(songs: List<Track>, start: Int = 0) {
        val m = _made.value ?: return
        val id = m.playlistId ?: return
        if (songs.isEmpty()) return
        asked = true
        asItWas.value = false
        player.setQueue(songs, start, PlaybackSource.Playlist(id, m.name))
        letGo = false
    }

    private fun Track.cover(): String? = albumArtPath?.takeIf { it.isNotBlank() } ?: albumArtUrl?.takeIf { it.isNotBlank() }

    private data class OnNow(val playlistId: Long?, val playing: Boolean, val song: Long?, val title: String?)

    private companion object {
        const val SETTLED_MS = 4_000L
        const val AT_ONCE_MS = 5_000L
        const val PATIENCE_MS = 60_000L
    }
}

/** How far Stash is with a mix's songs. */
enum class Filling {
    Looking,

    /** It has the songs that could be found without a connection, and looks for the rest once there is one. */
    Waiting,
    Over,
}

/** Whether Stash is still looking for a mix's songs. */
class MixWorks @Inject constructor(@ApplicationContext private val context: Context) {

    /** [Filling.Over] once the works that fill a mix (its refresh, the search for new songs, their linking) have all ended. */
    fun filling(recipeId: Long): Flow<Filling> {
        val manager = runCatching { WorkManager.getInstance(context) }.getOrNull() ?: return flowOf(Filling.Looking)
        fun states(name: String): Flow<List<WorkInfo.State>> = manager.getWorkInfosForUniqueWorkFlow(name).map { infos -> infos.map { it.state } }
        return combine(
            states("${StashMixRefreshWorker.ONE_SHOT_WORK_NAME}_$recipeId"),
            states(StashMixRefreshWorker.laterWorkName(recipeId)),
            states(StashDiscoveryWorker.ONE_SHOT_WORK_NAME),
            states(StashMixRefreshWorker.MATERIALIZE_WORK_NAME),
        ) { refresh, later, find, link -> fillingOf(refresh, later, find, link) }.distinctUntilChanged()
    }
}

/** Where a mix stands by its works: its own [refresh], what that left for [later], the search ([find]) and the linking ([link]). */
internal fun fillingOf(refresh: List<WorkInfo.State>, later: List<WorkInfo.State>, find: List<WorkInfo.State>, link: List<WorkInfo.State>): Filling = when {
    // Its own refresh has to have run; the others may have nothing to do.
    refresh.isEmpty() || refresh.any { !it.isFinished } -> Filling.Looking
    // Only a missing connection holds this one back. The search and the linking wait for the same.
    WorkInfo.State.ENQUEUED in later -> Filling.Waiting
    (later + find + link).all { it.isFinished } -> Filling.Over
    else -> Filling.Looking
}
