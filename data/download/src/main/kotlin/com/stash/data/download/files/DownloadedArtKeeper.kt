package com.stash.data.download.files

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Log
import com.stash.core.common.ArtUrlUpgrader
import com.stash.core.common.MeteredNetwork
import com.stash.core.data.db.dao.AlbumArtPathChange
import com.stash.core.data.db.dao.DownloadedArtRow
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.library.SongEdits
import com.stash.core.model.Track
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps a copy of every downloaded song's cover on the phone, so it shows with no connection (#928).
 *
 * No download recorded one: a downloaded song's row had only its cover URL, so offline its cover was
 * whatever Coil's disk cache still held (in `cacheDir`, 250 MB, which Android and phone cleaners
 * empty), and every place that draws it ([com.stash.core.model.Track.albumArtPath] first, then the URL)
 * went blank once that was gone, though the audio file carries the cover and [AlbumArtCache] may
 * still have it. A local import recorded one, but in `cacheDir` too. A download now keeps its own
 * cover as it lands ([DownloadedArtRecorder]); this pass is the backfill for every song that has
 * none, and the repair for a kept cover that has gone.
 *
 * A pass looks at the downloaded songs and gives each one with no cover file kept for good a copy
 * in [DownloadedArtStore], from the first of:
 *  1. the cover file it records, when that is in `cacheDir` and still there (an older import's);
 *  2. the cover [AlbumArtCache] still has for its URL (what its download embedded), when it is a
 *     full-size cover ([SHARP_PX]);
 *  3. the picture embedded in its audio file, when it is a full-size cover (Android's reader, and for
 *     an Ogg file the app's own parser when Android's finds none: [OggCoverReader]);
 *  4. its URL fetched as a download would ([AlbumArtCache.resolveArt]): on a network that isn't
 *     metered, or on any network when the phone has no picture of it at all. A smaller picture
 *     (downloads before Oct 2026 embedded 640px) is not kept while a full-size one is a cheap
 *     fetch away: Now Playing draws the kept copy first, as it does for every song with one;
 *  5. the bigger of the pictures 2 and 3 found, whatever its size.
 *
 * Songs of one album share their URL: the first one's copy is recorded for the next ones in the same
 * pass, so one album costs one look. No audio is downloaded again and no row changes but its
 * `album_art_path`, written only while it still holds what the pass looked at.
 *
 * When it runs: at start, then whenever the number of downloaded songs with no cover file changes
 * (any download, import or restore), at most once per [passGapMs]. A pass looks at no more than
 * [looksPerPass] audio files and fetches; the next one, a gap later, goes on from where it stopped,
 * so a big library is worked through in bounded steps.
 *
 * A song whose cover can't be found now is left alone until the next start, but one that found
 * nothing only for want of a connection is looked at again when a validated network comes back and
 * stays up for [networkSettleMs] (once per connection, not at every flap), with the same rules for a
 * metered one, and without reading its audio file again. A recorded cover file that has gone is
 * forgotten, so the song shows its URL online rather than nothing.
 *
 * The start's first pass reads every downloaded song, not only those with no cover file, but only
 * when there is something such a walk can repair: a recorded kept cover that has gone, or a song
 * whose cover file lives outside [DownloadedArtStore] (an older import's in `cacheDir`, a cloud
 * song's). Otherwise it reads only the songs with no cover file, as every later pass does. The start
 * also deletes the kept covers no song records any more ([SWEEP_MIN_AGE_MS]): a song deleted by a
 * sweep that doesn't look at covers leaves its cover behind.
 *
 * The repair of video frames: a song first downloaded from YouTube kept the video's frame as its
 * cover, and kept it when its row got an album cover since (a lossless match while it streamed, a
 * FLAC upgrade before Dec 2026, a sync). Once per start, after the walk above has nothing left, the
 * songs that keep a cover and whose cover address is NOT a YouTube thumbnail are read in pages
 * ([TrackDao.downloadedArtToRepairAfter]); a kept picture shaped like a video frame
 * ([PictureSize.isVideoFrame], read from the file's header, once per file) is replaced by the cover
 * at the row's address: the copy [AlbumArtCache] has, else a fetch on a network that isn't metered
 * (the phone already has a picture: the rule of rung 4). Nothing is looked up, no catalog is asked
 * and no audio file is touched. It shares the pass's [looksPerPass] and goes on from where it
 * stopped; a song it couldn't repair for want of such a network is looked at again at the next start.
 */
@Singleton
class DownloadedArtKeeper internal constructor(
    private val trackDao: TrackDao,
    private val store: DownloadedArtStore,
    private val sources: CoverSources,
    private val cacheDir: File,
    private val passGapMs: Long = PASS_GAP_MS,
    private val startDelayMs: Long = START_DELAY_MS,
    private val now: () -> Long = System::currentTimeMillis,
    private val looksPerPass: Int = LOOKS_PER_PASS,
    private val networkSettleMs: Long = NETWORK_SETTLE_MS,
    /** Covers to keep though no row records them: the first ones of songs the listener gave another. */
    private val keptToo: suspend () -> Set<String> = { emptySet() },
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        trackDao: TrackDao,
        store: DownloadedArtStore,
        albumArtCache: AlbumArtCache,
        scaler: EmbedArtScaler,
        songEdits: SongEdits,
    ) : this(
        trackDao, store, DeviceCoverSources(context, albumArtCache, scaler), context.cacheDir,
        keptToo = {
            songEdits.forgetGone(trackDao)
            songEdits.firstCovers()
        },
    )

    /** What the network allows now, for rung 4. */
    enum class Network { NONE, METERED, UNMETERED }

    /** Where a pass reads covers from. */
    internal interface CoverSources {
        /** The cover [AlbumArtCache] already has for [url], never fetched; null when it has none. */
        fun cached(url: String): ByteArray?

        /** The picture embedded in the audio at [audioPath] (a path or a `content://` URI), or null. */
        suspend fun embedded(audioPath: String): ByteArray?

        /** [bytes] fitted within the embed size, with its long side (0: not decodable); null when it can't be. */
        suspend fun fit(bytes: ByteArray): EmbedArtScaler.Fitted?

        fun network(): Network

        /** The network as it changes (validated or not, metered or not). Nothing by default. */
        fun networkChanges(): Flow<Network> = emptyFlow()

        /** The cover at [url], fetched as a download fetches it; null when that fails. */
        suspend fun fetched(trackId: Long, url: String): ByteArray?

        /** The size of the picture in [file], read from its header alone; null when it can't be told. */
        fun sizeOf(file: File): PictureSize? = null

        /** The size of the picture in [bytes], read from its header alone; null when it can't be told. */
        fun sizeOf(bytes: ByteArray): PictureSize? = null
    }

    /**
     * The songs a pass found no cover for, by id: the audio file it looked at (its path's hash, so a
     * new file is looked at again) and what happens next ([GAVE_UP], [WAITING], [RETRY]), packed in
     * one number: a big library with no connection at start fills it with one entry per song.
     */
    private val misses = ConcurrentHashMap<Long, Long>()

    private val passLock = Mutex()

    /** Whether the walk the start's first pass begins reads every row; null until that pass decides. */
    private var everyRowDue: Boolean? = null

    /** Where an unfinished walk stopped (the last id it looked at); 0 when the next pass starts a new one. */
    private var cursor = 0L

    /** Whether the walk in progress reads every row. */
    private var walkEveryRow = false

    /** Something changed during the walk in progress (a download, a network): walk again from the start once it ends. */
    @Volatile
    private var rewalk = false

    /** The last pass stopped before the end of its walk, or asked for another: the loop runs one more after the gap. */
    @Volatile
    private var more = false

    /** Where the repair of video frames stopped (the last id it looked at); [REPAIR_DONE] once it has read every song this start. */
    private var repairCursor = 0L

    /** Runs a pass shortly after start, then after downloads land or a connection comes back (see the class doc). Returns at once. */
    fun start(scope: CoroutineScope) {
        val wake = Channel<Unit>(Channel.CONFLATED)
        scope.launch {
            trackDao.observeDownloadedWithoutArtCount().distinctUntilChanged().collect {
                rewalk = true
                wake.trySend(Unit)
            }
        }
        scope.launch {
            // Starts as "down": a phone that starts offline retries once a network comes; one that starts
            // online finds nothing waiting by then (the start's pass had the network).
            var down = true
            sources.networkChanges()
                .map { it != Network.NONE }
                .distinctUntilChanged()
                .collectLatest { up ->
                    if (!up) {
                        down = true
                        return@collectLatest
                    }
                    if (!down) return@collectLatest
                    // A network that drops again within this cancels the wait (collectLatest): one retry per connection.
                    delay(networkSettleMs)
                    down = false
                    if (retryWaiting()) {
                        rewalk = true
                        wake.trySend(Unit)
                    }
                }
        }
        scope.launch {
            delay(startDelayMs)
            while (true) {
                wake.receive()
                try {
                    runPass()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "cover pass failed; the next one tries again", e)
                }
                if (more) wake.trySend(Unit)
                delay(passGapMs)
            }
        }
    }

    /** One pass (see the class doc); returns how many songs' cover files it recorded or forgot. */
    suspend fun runPass(): Int = passLock.withLock {
        if (everyRowDue == null) everyRowDue = startCheck()
        if (cursor == 0L) {
            walkEveryRow = everyRowDue == true
            rewalk = false
        }
        val budget = Budget(looksPerPass)
        val walked = walk(walkEveryRow, cursor, budget)
        val stoppedAfter = walked.stoppedAfter
        if (stoppedAfter != null) {
            cursor = stoppedAfter
            more = true
        } else {
            cursor = 0L
            if (walkEveryRow) everyRowDue = false
            more = rewalk
        }
        if (walked.written > 0) {
            Log.i(TAG, "kept the covers of ${walked.written} downloaded song(s) on the phone (every song: $walkEveryRow)")
        }
        // The repair of video frames, with what the pass has left to spend, once the walk has nothing left.
        var repaired = 0
        if (stoppedAfter == null && repairCursor != REPAIR_DONE) {
            val repair = repairWalk(repairCursor, budget)
            repaired = repair.written
            repairCursor = repair.stoppedAfter ?: REPAIR_DONE
            if (repair.stoppedAfter != null) more = true
            if (repaired > 0) Log.i(TAG, "replaced the kept video frame of $repaired downloaded song(s) with their album cover")
        }
        walked.written + repaired
    }

    /**
     * The start's look at [DownloadedArtStore]: deletes the kept covers no song or playlist records
     * (by name: a cover's name is its content; one written in the last [SWEEP_MIN_AGE_MS] is left, as
     * a download or an import saves its cover just before its row records it), and says whether the
     * first walk must read every row: a recorded kept cover has gone, or a downloaded song records a
     * cover file outside the store.
     */
    private suspend fun startCheck(): Boolean {
        val dirName = store.dir.name
        val files = store.dir.listFiles()?.filter { it.isFile }.orEmpty()
        val present = files.mapTo(HashSet()) { it.name }
        val recorded = (trackDao.artPathsIn(dirName) + keptToo()).mapTo(HashSet()) { File(it).name }
        val cutoff = now() - SWEEP_MIN_AGE_MS
        val swept = files.count { it.name !in recorded && it.lastModified() < cutoff && it.delete() }
        if (swept > 0) Log.i(TAG, "deleted $swept kept cover(s) no song shows any more")
        val gone = trackDao.downloadedArtPathsIn(dirName).count { File(it).name !in present }
        val elsewhere = trackDao.countDownloadedArtOutside(dirName)
        if (gone > 0 || elsewhere > 0) Log.i(TAG, "start: $gone kept cover(s) gone, $elsewhere song(s) with a cover file elsewhere")
        return gone > 0 || elsewhere > 0
    }

    /** What a [walk] did: the rows it wrote, and the last id it looked at when it stopped before the end (null: it reached the end). */
    private class Walked(val written: Int, val stoppedAfter: Long?)

    /** The audio files read and covers fetched in one pass, at most [looksPerPass]. */
    private class Budget(private val limit: Int) {
        private var spent = 0
        val exhausted: Boolean get() = spent >= limit
        fun spend() {
            spent++
        }
    }

    private suspend fun walk(everyRow: Boolean, from: Long, budget: Budget): Walked {
        // An album's URL -> the copy recorded for the first of its songs, for the most recent albums.
        val byUrl = recentUrls()
        val changes = ArrayList<AlbumArtPathChange>()
        var written = 0
        var after = from
        while (true) {
            val page = trackDao.downloadedArtAfter(after, PAGE, everyRow)
            if (page.isEmpty()) return Walked(written + flush(changes), stoppedAfter = null)
            for (row in page) {
                currentCoroutineContext().ensureActive()
                if (budget.exhausted) return Walked(written + flush(changes), stoppedAfter = after)
                changeFor(row, byUrl, budget)?.let(changes::add)
                after = row.id
            }
            if (changes.size >= FLUSH_EVERY) written += flush(changes)
        }
    }

    /** The repair of video frames (see the class doc), from the song after [from]. */
    private suspend fun repairWalk(from: Long, budget: Budget): Walked {
        // A kept cover's path -> whether it is shaped like a video frame; an album's URL -> the cover kept in the frame's place
        // ("" when it has none to give now). Both for the most recent albums: an album's songs sit together.
        val framed = recent<Boolean>()
        val byUrl = recent<String>()
        val changes = ArrayList<AlbumArtPathChange>()
        var written = 0
        var after = from
        while (true) {
            val page = trackDao.downloadedArtToRepairAfter(after, PAGE, store.dir.name)
            if (page.isEmpty()) return Walked(written + flush(changes), stoppedAfter = null)
            for (row in page) {
                currentCoroutineContext().ensureActive()
                if (budget.exhausted) return Walked(written + flush(changes), stoppedAfter = after)
                repairFor(row, framed, byUrl, budget)?.let(changes::add)
                after = row.id
            }
            if (changes.size >= FLUSH_EVERY) written += flush(changes)
        }
    }

    /** The album cover to keep in place of [row]'s kept video frame, or null to leave its cover as it is. */
    private suspend fun repairFor(
        row: DownloadedArtRow,
        framed: MutableMap<String, Boolean>,
        byUrl: MutableMap<String, String>,
        budget: Budget,
    ): AlbumArtPathChange? {
        val url = row.albumArtUrl?.takeIf { it.isNotBlank() } ?: return null
        // A video's thumbnail as the address: the frame IS this song's cover. (The query leaves these out; the rule is here.)
        if (ArtUrlUpgrader.isYouTubeVideoThumbnail(url)) return null
        val recorded = row.albumArtPath?.takeIf { it.isNotBlank() } ?: return null
        val file = File(recorded)
        if (!file.path.startsWith(storePrefix)) return null
        val isFrame = framed.getOrPut(recorded) {
            budget.spend()
            sources.sizeOf(file)?.isVideoFrame == true
        }
        if (!isFrame) return null
        val kept = byUrl.getOrPut(url) { albumCoverAt(row.id, url, budget)?.let(store::save).orEmpty() }
        if (kept.isEmpty() || kept == recorded) return null
        return AlbumArtPathChange(row.id, row.albumArtPath, kept)
    }

    /**
     * The cover at [url] for the repair: the copy [AlbumArtCache] has, else fetched, but only on a
     * network that isn't metered (the phone has a picture of the song already). Null when there is
     * none to be had now, or when it is itself shaped like a video frame: nothing better to keep.
     */
    private suspend fun albumCoverAt(trackId: Long, url: String, budget: Budget): ByteArray? {
        val bytes = sources.cached(url)?.let { readable(it) }?.bytes
            ?: run {
                if (sources.network() != Network.UNMETERED) return null
                budget.spend()
                sources.fetched(trackId, url)
            }
            ?: return null
        return bytes.takeUnless { sources.sizeOf(it)?.isVideoFrame == true }
    }

    /** What [row]'s cover file should become, or null to leave it. */
    private suspend fun changeFor(row: DownloadedArtRow, byUrl: MutableMap<String, String>, budget: Budget): AlbumArtPathChange? {
        val recorded = row.albumArtPath?.takeIf { it.isNotBlank() }
        // Not a file path (a content:// cover): not ours to judge.
        if (recorded != null && !File(recorded).isAbsolute) return null
        val recordedFile = recorded?.let(::File)?.takeIf { it.isFile && it.length() > 0 }
        // Kept for good already.
        if (recordedFile != null && !isInCache(recordedFile)) return null

        val missed = missState(row)
        if (missed == GAVE_UP || missed == WAITING) return null
        val url = row.albumArtUrl?.takeIf { it.isNotBlank() }
        var waitsForNetwork = false
        val kept = recordedFile?.let(::readOrNull)?.let(store::save)
            ?: url?.let(byUrl::get)
            ?: coverFor(row, url, fileHasNone = missed == RETRY, budget).let { found ->
                waitsForNetwork = found.waitsForNetwork
                found.bytes?.let(store::save)
            }
        if (kept != null) {
            if (missed != null) misses.remove(row.id)
            if (url != null) byUrl.putIfAbsent(url, kept)
            return AlbumArtPathChange(row.id, row.albumArtPath, kept)
        }
        misses[row.id] = missEntry(if (waitsForNetwork) WAITING else GAVE_UP, row.filePath)
        // A recorded cover that has gone shows nothing, not even the URL: forget it.
        return if (recorded != null && recordedFile == null) AlbumArtPathChange(row.id, row.albumArtPath, null) else null
    }

    /** What rungs 2 to 5 found: a cover, or none and whether a connection could have found one. */
    private class Found(val bytes: ByteArray?, val waitsForNetwork: Boolean = false)

    /** Rungs 2 to 5 of the class doc. [fileHasNone]: the audio file was read before and holds no picture. */
    private suspend fun coverFor(row: DownloadedArtRow, url: String?, fileHasNone: Boolean, budget: Budget): Found {
        val cached = url?.let(sources::cached)?.let { readable(it) }
        if (cached != null && cached.longSidePx >= SHARP_PX) return Found(cached.bytes)
        val embedded = if (fileHasNone) null else sources.embedded(row.filePath).also { budget.spend() }?.let { readable(it) }
        // A file whose picture is a video's frame while the row's address is an album cover (a FLAC tagged before
        // Dec 2026 from a row that still had the thumbnail): the address is the cover, the frame only the last resort.
        val frameOverCover = embedded != null && url != null && !ArtUrlUpgrader.isYouTubeVideoThumbnail(url) &&
            sources.sizeOf(embedded.bytes)?.isVideoFrame == true
        if (embedded != null && embedded.longSidePx >= SHARP_PX && !frameOverCover) return Found(embedded.bytes)
        val onPhone = listOfNotNull(cached, embedded).maxByOrNull { it.longSidePx }
        var network = Network.NONE
        if (url != null) {
            network = sources.network()
            val fetch = network == Network.UNMETERED || (network == Network.METERED && onPhone == null)
            if (fetch) {
                budget.spend()
                sources.fetched(row.id, url)?.let { return Found(it) }
            }
        }
        return Found(onPhone?.bytes, waitsForNetwork = onPhone == null && url != null && network == Network.NONE)
    }

    /** [bytes] fitted within the embed size, or null when they aren't a picture that can be read. */
    private suspend fun readable(bytes: ByteArray): EmbedArtScaler.Fitted? = sources.fit(bytes)?.takeIf { it.longSidePx > 0 }

    /** The songs that found nothing for want of a connection are looked at again. True when there were any. */
    private suspend fun retryWaiting(): Boolean = passLock.withLock {
        var any = false
        for (entry in misses.entries) {
            if (stateOf(entry.value) == WAITING) {
                entry.setValue(withState(entry.value, RETRY))
                any = true
            }
        }
        if (any) Log.i(TAG, "a connection is back: looking again for the covers it can bring")
        any
    }

    /** [row]'s miss state, or null when this file of it was never missed. */
    private fun missState(row: DownloadedArtRow): Int? {
        val entry = misses[row.id] ?: return null
        return if ((entry and HASH_MASK) == (row.filePath.hashCode().toLong() and HASH_MASK)) stateOf(entry) else null
    }

    private fun missEntry(state: Int, filePath: String): Long = withState(filePath.hashCode().toLong() and HASH_MASK, state)

    private fun stateOf(entry: Long): Int = (entry ushr 32).toInt()

    private fun withState(entry: Long, state: Int): Long = (state.toLong() shl 32) or (entry and HASH_MASK)

    private suspend fun flush(changes: MutableList<AlbumArtPathChange>): Int {
        if (changes.isEmpty()) return 0
        val written = trackDao.setAlbumArtPaths(changes.toList())
        changes.clear()
        return written
    }

    private val cacheDirPrefix: String by lazy { canonical(cacheDir) + File.separator }

    private val storePrefix: String by lazy { store.dir.absolutePath + File.separator }

    /** A kept cover (most of them) is known not to be in `cacheDir` without resolving its path. */
    private fun isInCache(file: File): Boolean =
        !file.path.startsWith(storePrefix) && canonical(file).startsWith(cacheDirPrefix)

    private fun canonical(file: File): String = try {
        file.canonicalPath
    } catch (e: IOException) {
        file.absolutePath
    }

    private fun readOrNull(file: File): ByteArray? = try {
        file.readBytes().takeIf { it.isNotEmpty() }
    } catch (e: IOException) {
        null
    }

    companion object {
        private const val TAG = "DownloadedArt"

        /** An embedded picture this big on its long side is a full-size cover (embeds are 1200px since Oct 2026). */
        const val SHARP_PX = 1000

        /** Rows read at a time, by id. */
        private const val PAGE = 500

        /** Cover files recorded per transaction: the library's lists read the table again once per flush. */
        private const val FLUSH_EVERY = 100

        /** The least time between two passes: a sync lands a song every second or so. */
        const val PASS_GAP_MS = 10_000L

        /** A kept cover no song records is deleted once it is this old. */
        const val SWEEP_MIN_AGE_MS = 60 * 60 * 1000L

        /** Out of the cold start's way. */
        const val START_DELAY_MS = 5_000L

        /** Audio files read and covers fetched per pass; the next pass goes on from there. */
        const val LOOKS_PER_PASS = 500

        /** How long a network must stay up before the songs that waited for one are looked at again. */
        const val NETWORK_SETTLE_MS = 30_000L

        /** Albums whose kept copy a pass remembers, so their next songs cost no look. */
        private const val URLS_REMEMBERED = 1_000

        /** Miss states. */
        private const val GAVE_UP = 0 // looked with what there was: not again until the next start
        private const val WAITING = 1 // nothing on the phone, no connection: again when one comes back
        private const val RETRY = 2 // the connection is back: look again, but not in the audio file (it has no picture)

        private const val HASH_MASK = 0xFFFF_FFFFL

        /** [repairCursor] once the repair of video frames has read every song. */
        private const val REPAIR_DONE = -1L

        private fun recentUrls(): MutableMap<String, String> = recent()

        private fun <V> recent(): MutableMap<String, V> = object : LinkedHashMap<String, V>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?): Boolean = size > URLS_REMEMBERED
        }
    }
}

/** A picture's width and height in pixels. */
internal data class PictureSize(val width: Int, val height: Int) {
    /**
     * Shaped like a video's frame, not like a cover: at least 4:3 wide (YouTube's thumbnails are 16:9,
     * its older ones 4:3 with bars). An album cover is square, give or take a scan's few pixels.
     */
    val isVideoFrame: Boolean get() = height > 0 && width * 10 >= height * 13
}

/** [DownloadedArtKeeper.CoverSources] on the phone. */
internal class DeviceCoverSources(
    private val context: Context,
    private val albumArtCache: AlbumArtCache,
    private val scaler: EmbedArtScaler,
    /** Android's reader; a test stands in for it. */
    private val androidReader: (String) -> ByteArray? = { path -> retrieverPicture(context, path) },
) : DownloadedArtKeeper.CoverSources {

    override fun cached(url: String): ByteArray? = try {
        albumArtCache.cachedArt(url)?.readBytes()?.takeIf { it.isNotEmpty() }
    } catch (e: IOException) {
        null
    }

    /**
     * Android's reader first. When it finds nothing, the app's own Ogg parser: Android's reader is the
     * phone maker's, and an Opus or Vorbis file's cover is a Vorbis comment ([OggCoverReader]) that not
     * every one reads. (A `.webm` never carries a cover: nothing writes one into it.)
     */
    override suspend fun embedded(audioPath: String): ByteArray? = withContext(Dispatchers.IO) {
        androidReader(audioPath)?.takeIf { it.isNotEmpty() } ?: oggPicture(audioPath)
    }

    private suspend fun oggPicture(audioPath: String): ByteArray? = try {
        if (audioPath.startsWith("content://")) {
            context.contentResolver.openFileDescriptor(Uri.parse(audioPath), "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { OggCoverReader.read(it.channel) }
            }
        } else {
            OggCoverReader.read(File(audioPath.removePrefix("file://")))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // A revoked SAF grant, a pipe that can't seek: no picture from it.
        null
    }

    override suspend fun fit(bytes: ByteArray): EmbedArtScaler.Fitted? = scaler.fit(bytes, AlbumArtCache.EMBED_PX)

    override fun sizeOf(file: File): PictureSize? = sized { BitmapFactory.decodeFile(file.path, it) }

    override fun sizeOf(bytes: ByteArray): PictureSize? = sized { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it) }

    /** Only the header is read (`inJustDecodeBounds`): no pixels are decoded. */
    private fun sized(read: (BitmapFactory.Options) -> Unit): PictureSize? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        read(bounds)
        PictureSize(bounds.outWidth, bounds.outHeight).takeIf { it.width > 0 && it.height > 0 }
    } catch (e: Exception) {
        null
    }

    override fun network(): DownloadedArtKeeper.Network {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return DownloadedArtKeeper.Network.NONE
        val caps = runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
            ?: return DownloadedArtKeeper.Network.NONE
        return classify(caps)
    }

    /** The default network as it changes: each change of its capabilities, and NONE-or-the-next when it is lost. */
    override fun networkChanges(): Flow<DownloadedArtKeeper.Network> = callbackFlow {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: android.net.Network, caps: NetworkCapabilities) {
                trySend(classify(caps))
            }

            override fun onLost(network: android.net.Network) {
                trySend(network())
            }
        }
        val cm = context.getSystemService(ConnectivityManager::class.java)
            ?.takeIf { runCatching { it.registerDefaultNetworkCallback(callback) }.isSuccess }
        if (cm == null) {
            // No way to hear of a network: the songs that wait for one are looked at again at the next start.
            close()
            return@callbackFlow
        }
        awaitClose { runCatching { cm.unregisterNetworkCallback(callback) } }
    }.conflate()

    private fun classify(caps: NetworkCapabilities): DownloadedArtKeeper.Network = when {
        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> DownloadedArtKeeper.Network.NONE
        MeteredNetwork.isMetered(caps) -> DownloadedArtKeeper.Network.METERED
        else -> DownloadedArtKeeper.Network.UNMETERED
    }

    override suspend fun fetched(trackId: Long, url: String): ByteArray? = try {
        albumArtCache.resolveArt(Track(id = trackId, title = "", artist = "", albumArtUrl = url))
            ?.readBytes()?.takeIf { it.isNotEmpty() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private companion object {
        /** The picture Android's reader finds in the audio at [audioPath], or null. */
        fun retrieverPicture(context: Context, audioPath: String): ByteArray? {
            val retriever = MediaMetadataRetriever()
            return try {
                if (audioPath.startsWith("content://")) {
                    retriever.setDataSource(context, Uri.parse(audioPath))
                } else {
                    val file = File(audioPath.removePrefix("file://"))
                    if (!file.isFile) return null
                    retriever.setDataSource(file.absolutePath)
                }
                retriever.embeddedPicture?.takeIf { it.isNotEmpty() }
            } catch (e: Exception) {
                // An unreadable file (or a revoked SAF grant): no picture from it.
                null
            } finally {
                runCatching { retriever.release() }
            }
        }
    }
}
