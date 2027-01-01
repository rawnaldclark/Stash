package com.stash.data.download.shrink

import android.util.Log
import com.stash.core.data.db.dao.ShrinkableTrack
import com.stash.core.data.db.dao.TrackDao
import com.stash.data.download.files.LibraryRewriteGate
import com.stash.data.download.lossless.LosslessQualityTier
import com.stash.data.download.lossless.LosslessSourcePreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** What [level] would do to the library. */
data class ShrinkPlan(
    val level: ShrinkLevel,
    /** The songs that change, the one that gives most back first. */
    val songs: List<ShrinkableTrack>,
    /** Their size now, and after. */
    val fromBytes: Long,
    val toBytes: Long,
) {
    val freedBytes: Long get() = fromBytes - toBytes
}

/**
 * @property libraryBytes all the music in the library, whatever its format, as its rows say.
 * @property songs how many songs that is.
 * @property covers some of its covers, to draw it with.
 */
data class ShrinkPlans(val libraryBytes: Long, val songs: Int, val levels: List<ShrinkPlan>, val covers: List<String> = emptyList()) {
    operator fun get(level: ShrinkLevel): ShrinkPlan = levels.first { it.level == level }
}

/**
 * Shrink my library: what each level would give back, and the run that does it, one song at a time ([SongShrinker]).
 *
 * The run is done by [ShrinkLibraryWorker], so it goes on when the screen is left, and it is saved after every song, so it
 * goes on where it was after a pause or a restart. While it runs no other pass may rewrite the library's files
 * ([LibraryRewriteGate]).
 */
@Singleton
class LibraryShrinker internal constructor(
    private val trackDao: TrackDao,
    private val shrinker: SongShrinker,
    private val store: ShrinkRunStore,
    private val gate: LibraryRewriteGate,
    private val prefs: LosslessSourcePreferences,
    private val work: ShrinkWork,
    private val scope: CoroutineScope,
) {
    @Inject constructor(
        trackDao: TrackDao,
        shrinker: SongShrinker,
        store: ShrinkRunStore,
        gate: LibraryRewriteGate,
        prefs: LosslessSourcePreferences,
        work: ShrinkWork,
    ) : this(trackDao, shrinker, store, gate, prefs, work, CoroutineScope(SupervisorJob() + Dispatchers.Default))

    private val _run = MutableStateFlow<ShrinkRun?>(null)

    /** The run that is going, paused, or done and not yet put away; null without one. */
    val run: StateFlow<ShrinkRun?> = _run.asStateFlow()

    private val _now = MutableStateFlow<Long?>(null)

    /** The song being worked on. */
    val now: StateFlow<Long?> = _now.asStateFlow()

    private val lock = Mutex()
    private var loaded = false

    /** Another whole-library pass that has to end first ("move library", "reorganize"); null when none does. */
    val blockedBy: String? get() = gate.heldBy?.takeIf { it != OWNER }

    /** Brings back the run of an app that was closed. Asked for by the screens that show it. */
    suspend fun load() = lock.withLock {
        if (loaded) return@withLock
        loaded = true
        val saved = store.load() ?: return@withLock
        // Its worker is gone for good (cancelled from the notification, or the app's data was moved): it waits for a tap.
        _run.value = if (saved.phase == ShrinkRun.Phase.RUNNING && !work.isAlive()) saved.copy(phase = ShrinkRun.Phase.PAUSED) else saved
    }

    suspend fun plans(): ShrinkPlans = withContext(Dispatchers.Default) {
        val songs = trackDao.getShrinkable().map { shrinker.known(it) }
        ShrinkPlans(
            libraryBytes = trackDao.downloadedBytesTotal(),
            songs = trackDao.downloadedCount(),
            levels = ShrinkLevel.entries.map { planOf(it, songs) },
            covers = trackDao.biggestCovers(COVERS),
        )
    }

    /** Starts shrinking [plan]'s songs. Does nothing while another run is unfinished. */
    suspend fun start(plan: ShrinkPlan, libraryBytes: Long) {
        load()
        lock.withLock {
            if (_run.value?.let { it.phase != ShrinkRun.Phase.DONE } == true || plan.songs.isEmpty()) return
            put(ShrinkRun(plan.level, plan.songs.map { it.id }, libraryBytes = libraryBytes))
        }
        work.start()
    }

    suspend fun pause() {
        change { if (it.phase == ShrinkRun.Phase.RUNNING) it.copy(phase = ShrinkRun.Phase.PAUSED) else it }
        work.stop()
    }

    suspend fun carryOn() {
        change { if (it.phase == ShrinkRun.Phase.PAUSED) it.copy(phase = ShrinkRun.Phase.RUNNING) else it }
        work.start()
    }

    /** Ends it where it is: the songs done stay small, the rest stay as they are. */
    suspend fun stop() {
        change { it.copy(phase = ShrinkRun.Phase.DONE) }
        work.stop()
    }

    /** The listener has seen how it went. */
    suspend fun putAway() = lock.withLock { if (_run.value?.phase == ShrinkRun.Phase.DONE) put(null) }

    /** What [level] means for new downloads: a FLAC quality, or a smaller file made of each one that comes in. */
    suspend fun useForNewDownloads(level: ShrinkLevel) {
        val tier: LosslessQualityTier? = level.tier
        if (tier != null) prefs.setQualityTier(tier) else prefs.setSmallerDownloads(level.name)
    }

    val smallerDownloads: Flow<LosslessSourcePreferences.SmallerDownloads?> get() = prefs.smallerDownloads

    /** The worker's part: the run, to its end. [onSong] hears of every song before it is taken. */
    internal suspend fun work(onSong: suspend (ShrinkRun) -> Unit) {
        load()
        _run.value?.takeIf { it.phase == ShrinkRun.Phase.RUNNING }?.let { onSong(it) } ?: return
        // Another pass has the library (a few new songs being made smaller, or a move): this one is next.
        while (!gate.tryAcquire(OWNER)) delay(GATE_POLL_MS)
        try {
            while (true) {
                val run = _run.value?.takeIf { it.phase == ShrinkRun.Phase.RUNNING } ?: break
                val again = run.done >= run.songs.size
                val id = if (again) run.inUse.firstOrNull() else run.songs[run.done]
                if (id == null) {
                    change { it.copy(phase = ShrinkRun.Phase.DONE) }
                    break
                }
                _now.value = id
                onSong(run)
                suspend fun settle(outcome: SongShrinker.Outcome) = change { if (again) it.afterAll(id, outcome) else it.after(id, outcome) }
                val outcome = shrinker.shrink(id, run.level, onShrunk = { settle(SongShrinker.Outcome.Shrunk(it)) })
                if (outcome !is SongShrinker.Outcome.Shrunk) settle(outcome)
            }
        } finally {
            _now.value = null
            gate.release(OWNER)
        }
        _run.value?.let { Log.i(TAG, "${it.level} ${it.phase}: ${it.shrunk} of ${it.songs.size} songs, ${it.freedBytes / (1024 * 1024)} MB back, ${it.left.size} left as they were") }
    }

    /** The worker was stopped: for good (Pause on its notification), or by Android, which starts it again. */
    internal fun onStopped() {
        scope.launch {
            delay(STOP_SETTLES_MS)
            if (!work.isAlive()) change { if (it.phase == ShrinkRun.Phase.RUNNING) it.copy(phase = ShrinkRun.Phase.PAUSED) else it }
        }
    }

    private suspend fun change(how: (ShrinkRun) -> ShrinkRun) = lock.withLock { _run.value?.let { put(how(it)) } }

    private suspend fun put(run: ShrinkRun?) {
        _run.value = run
        store.save(run)
    }

    companion object {
        private const val TAG = "LibraryShrinker"
        internal const val OWNER = "Shrink my library"
        private const val GATE_POLL_MS = 1_000L
        private const val COVERS = 24
        private const val STOP_SETTLES_MS = 700L

        internal fun planOf(level: ShrinkLevel, songs: List<ShrinkableTrack>): ShrinkPlan {
            val changing = songs.mapNotNull { song -> ShrinkEstimate.after(song, level)?.let { song to it } }
                // Two songs can share one file, which is made small once.
                .distinctBy { (song, _) -> song.filePath }
                .sortedByDescending { (song, after) -> song.fileSizeBytes - after }
            return ShrinkPlan(level, changing.map { it.first }, changing.sumOf { it.first.fileSizeBytes }, changing.sumOf { it.second })
        }
    }
}
