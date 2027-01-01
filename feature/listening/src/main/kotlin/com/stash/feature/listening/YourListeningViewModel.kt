package com.stash.feature.listening

import android.util.Log
import androidx.annotation.VisibleForTesting
import com.stash.core.data.genre.ArtistGenreRepository
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.listening.DayRange
import com.stash.core.data.listening.ListeningHistoryPreference
import com.stash.core.data.listening.ListeningHistoryRepository
import com.stash.core.data.listening.ListeningRange
import com.stash.core.data.listening.ListeningStatsCalculator
import com.stash.core.data.listening.RecentPlay
import com.stash.core.data.listening.RecentPlayTracks
import com.stash.core.data.mapper.toDomain
import com.stash.core.media.PlayerRepository
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.model.PlaybackSource
import com.stash.core.model.Track
import com.stash.feature.listening.stats.ListeningInsights
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.CancellationException
import com.stash.feature.listening.recap.RecapAvailability
import com.stash.feature.listening.recap.RecapOffer
import com.stash.feature.listening.recap.readRecapOffer
import java.time.LocalDate
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * What Home's "Your listening" section shows. Null = nothing to show: still loading, or no listen
 * yet (no empty pills on day one; the section appears with the first listen).
 */
data class YourListeningState(
    /**
     * The rail: the albums, playlists (mixes, Liked songs) and songs heard most recently, newest first, each once
     * ([recentRail]); the one playing now is marked.
     */
    val recent: List<RecentItem>,
    /** Listens today, for the History card ("12 plays today"). */
    val todayPlays: Int,
    /** When the newest listen started (epoch ms). */
    val lastPlayedAt: Long,
    /** History paused in Settings: the History card says so. */
    val paused: Boolean,
    /** The clock the ages were worked out at (epoch ms), so "2 h ago" moves on while Home is open. */
    val nowMs: Long,
    /** The last 7 days, for the summary card. */
    val week: WeekSummary = WeekSummary.EMPTY,
    /** The #1 song of the last 30 days, for the Top songs door (its title and cover); null when there's none. */
    val topSong: Track? = null,
    /** The recap on the Recap card ("Your October so far"); null when no period has enough listens. */
    val recap: RecapOffer? = null,
)

/** Home's summary card: the last 7 days (today and the 6 before), "Last 7 days" on screen. */
data class WeekSummary(
    val listenedMs: Long,
    val plays: Int,
    /** Some of [listenedMs] is estimated from song length: the card says "about". */
    val estimated: Boolean,
    /** Listening time per day, oldest first, today last (7 values). */
    val bars: List<Long>,
    /** Consecutive listening days ending today (or yesterday). */
    val streak: Int,
    /** Different songs heard in the 7 days. */
    val songs: Int = 0,
    /** The last of the 7 days (today, epoch day): names the bars' days ("M T W …"). */
    val today: Long = 0,
) {
    companion object {
        val EMPTY = WeekSummary(0, 0, false, List(7) { 0L }, 0)
    }
}

/**
 * Feeds [YourListeningSection]: the rail (albums, playlists and songs heard last, the one playing marked),
 * today's count and the pause state, refreshed on every new or removed listen, as the player moves on, and
 * once a minute for the ages (stopped while Home isn't shown).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class YourListeningViewModel @VisibleForTesting internal constructor(
    private val history: ListeningHistoryRepository,
    historyPreference: ListeningHistoryPreference,
    private val playerRepository: PlayerRepository,
    private val connectivityMonitor: ConnectivityMonitor,
    private val clock: Flow<Long>,
    computeDispatcher: CoroutineDispatcher,
    /** Asks for genres of newly listened artists ([ArtistGenreRepository.requestRefresh]). */
    requestGenreRefresh: () -> Unit = {},
    /** Lets the genre request through at most once a day (shared by every Home in the process). */
    genreGate: DailyGate = GenreRefreshGate,
    /** An album's, a playlist's or the Liked list's songs, to play its card ([RecentPlayTracks.tracksFor]). */
    private val cardTracks: suspend (RecentPlay, Boolean) -> List<Track> = { _, _ -> emptyList() },
) : ViewModel() {

    @Inject
    constructor(
        history: ListeningHistoryRepository,
        historyPreference: ListeningHistoryPreference,
        playerRepository: PlayerRepository,
        connectivityMonitor: ConnectivityMonitor,
        genres: ArtistGenreRepository,
        recentPlayTracks: RecentPlayTracks,
    ) : this(
        history, historyPreference, playerRepository, connectivityMonitor, minuteClock(), Dispatchers.Default,
        { genres.requestRefresh(unmeteredOnly = true) },
        cardTracks = recentPlayTracks::tracksFor,
    )

    init {
        // Home's section shows the week, not genres, but asking here (once a day, on Wi-Fi) means
        // the genres are usually in by the time Your listening opens.
        if (genreGate.tryPass(history.today())) {
            runCatching(requestGenreRefresh).onFailure { Log.w(TAG, "genre refresh request failed", it) }
        }
    }

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 1)

    /** One-off messages for a toast ("This song isn't downloaded…"). */
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val today: Flow<Long> = clock.map { history.today() }.distinctUntilChanged()

    /**
     * Today's count, the last 7 days' numbers and the streak, from the week's totals and one
     * day-count read back to the first listen (as Your listening reads it, so both show the same
     * streak however long it is).
     */
    private val days: Flow<Pair<Int, WeekSummary>> = today.flatMapLatest { t ->
        val week = DayRange(t - 6, t)
        flow {
            // No listen yet: nothing before today to count (the section shows with the first one).
            val first = history.firstListenDay() ?: week.fromDay
            emitAll(combine(
                history.observeTotals(week),
                history.observeDayCounts(DayRange(minOf(first, week.fromDay), t)),
            ) { totals, counts ->
            val byDay = counts.associateBy { it.day }
            val summary = WeekSummary(
                listenedMs = totals.listenedMs,
                plays = totals.plays,
                estimated = totals.estimatedPlays > 0,
                bars = (week.fromDay..week.toDay).map { byDay[it]?.listenedMs ?: 0L },
                streak = ListeningStatsCalculator.currentStreak(counts, t)?.days ?: 0,
                songs = totals.songs,
                today = t,
            )
            (byDay[t]?.plays ?: 0) to summary
            })
        }
    }.distinctUntilChanged()

    /** The last 30 days' #1 song, counted the way Top songs counts (one row per song), with its cover. */
    private val topSong: Flow<Track?> = today.flatMapLatest { t ->
        history.observeTopTracks(ListeningRange.Days30.toDayRange(t), ListeningInsights.SCAN_LIMIT)
    }.map { ListeningInsights.mergeSameSongs(it).firstOrNull()?.track?.toDomain() }.distinctUntilChanged()

    /**
     * The Recap card's recap (PHASE3-STORY-SPEC: Dec 1 – Jan 15 the year, a month's first week last
     * month, else this month so far; each needs 20 listens), read again when today moves on or a
     * listen lands (the week's totals change). Null on a failed read: the card simply isn't shown.
     */
    private val recap: Flow<RecapOffer?> = today.flatMapLatest { t ->
        history.observeTotals(DayRange(t - 6, t)).map { it.plays }.distinctUntilChanged().mapLatest {
            try {
                readRecapOffer(history, RecapAvailability.doorCandidates(LocalDate.ofEpochDay(t)), t)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "recap offer failed", e)
                null
            }
        }
    }.onStart { emit(null) }.distinctUntilChanged()

    /**
     * What plays now, as the rail marks it: what the song playing is played from ([PlayerRepository.playedFrom]:
     * nothing when it didn't come with the queue's album or playlist), the song, and whether it plays.
     */
    private val nowOn: Flow<NowOn> = playerRepository.playerState
        .map { player ->
            val track = player.currentTrack ?: return@map NowOn.NOTHING
            NowOn(playerRepository.playedFrom(track.id), track, player.isPlaying || player.playWhenReady)
        }
        .distinctUntilChanged()

    /** The rail ([recentRail]), marked as the player moves on. */
    private val rail: Flow<List<RecentItem>> =
        combine(history.observeRecentPlays(), nowOn) { plays, now -> recentRail(plays, now) }.distinctUntilChanged()

    val state: StateFlow<YourListeningState?> = combine(
        rail,
        days,
        historyPreference.paused,
        clock,
        combine(topSong, recap, ::Pair),
    ) { recent, (todayCount, week), paused, now, (top, recapOffer) ->
        if (recent.isEmpty()) {
            null
        } else {
            YourListeningState(
                recent = recent,
                todayPlays = todayCount,
                lastPlayedAt = recent.first().play.lastPlayedAt,
                paused = paused,
                nowMs = now,
                week = week,
                topSong = top,
                recap = recapOffer,
            )
        }
    }.flowOn(computeDispatcher).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * A tap on [item]'s card. The card that plays now (it wears "Playing") opens Now Playing ([openNowPlaying]):
     * starting it over, or carrying on what already plays, would do nothing the listener can see. Any other card
     * plays ([playRecent]).
     */
    fun tapRecent(item: RecentItem, openNowPlaying: () -> Unit) {
        if (item.playing) openNowPlaying() else playRecent(item)
    }

    /**
     * Plays [item] from the rail. A song plays with the rail's other songs around it (as the rail did before it
     * held albums and playlists). An album, a playlist or the Liked list plays from its start, as its page lists
     * it now, under its own name; when it is already the queue (paused), it carries on instead.
     */
    fun playRecent(item: RecentItem) {
        if (item.play is RecentPlay.Song) {
            playSong(item)
            return
        }
        viewModelScope.launch {
            val player = playerRepository.playerState.value
            val current = player.currentTrack?.let { playerRepository.playedFrom(it.id) }
            if (item.isQueueOf(current)) {
                playerRepository.play()
                return@launch
            }
            val online = connectivityMonitor.isConnected()
            val tracks = try {
                cardTracks(item.play, online)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "couldn't read the songs of ${item.key}", e)
                emptyList()
            }
            if (tracks.isEmpty()) {
                _messages.tryEmit(if (online) CARD_NOTHING_LEFT else TOP_NEEDS_CONNECTION)
                return@launch
            }
            when (val plan = planPlay(tracks, 0, online, tapped = false, noneMessage = TOP_NEEDS_CONNECTION)) {
                is PlayPlan.Play -> playerRepository.setQueue(plan.tracks, plan.startIndex, item.source)
                is PlayPlan.Blocked -> _messages.tryEmit(plan.message)
            }
        }
    }

    /** A song card: the song, with the rail's other songs around it, newest first. */
    private fun playSong(item: RecentItem) {
        val songs = state.value?.recent.orEmpty().filter { it.play is RecentPlay.Song }.map { it.track }
        val index = songs.indexOfFirst { it.id == item.track.id }.takeIf { it >= 0 } ?: return
        viewModelScope.launch {
            when (val plan = planPlay(songs, index, connectivityMonitor.isConnected(), tapped = true)) {
                is PlayPlan.Play -> playerRepository.playSongFromList(plan.tracks, plan.startIndex, PlaybackSource.Listening(RECENT_LABEL))
                is PlayPlan.Blocked -> _messages.tryEmit(plan.message)
            }
        }
    }

    companion object {
        private const val TAG = "YourListening"

        /** The "Playing from" line of a queue started from the rail. */
        const val RECENT_LABEL = "Recently played"

        /** The current time now and then once a minute, while collected. */
        private fun minuteClock(): Flow<Long> = flow {
            while (true) {
                emit(System.currentTimeMillis())
                delay(60_000)
            }
        }
    }
}

/** Lets something through once per day. */
fun interface DailyGate {
    /** True (and the day is spent) the first time it's asked on [day]; false after that day. */
    fun tryPass(day: Long): Boolean
}

/** Lets the first ask of each day through, for as long as it lives. */
internal class OncePerDayGate : DailyGate {
    private var lastDay = Long.MIN_VALUE

    @Synchronized
    override fun tryPass(day: Long): Boolean {
        if (day == lastDay) return false
        lastDay = day
        return true
    }
}

/** Home's once-a-day genre request, for the life of the process. */
internal val GenreRefreshGate: DailyGate = OncePerDayGate()
