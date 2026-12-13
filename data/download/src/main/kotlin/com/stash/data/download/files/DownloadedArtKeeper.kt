package com.stash.data.download.files

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Log
import com.stash.core.common.MeteredNetwork
import com.stash.core.data.db.dao.AlbumArtPathChange
import com.stash.core.data.db.dao.DownloadedArtRow
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.model.Track
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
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
 * still have it. A local import recorded one, but in `cacheDir` too.
 *
 * A pass looks at the downloaded songs and gives each one with no cover file kept for good a copy
 * in [DownloadedArtStore], from the first of:
 *  1. the cover file it records, when that is in `cacheDir` and still there (an older import's);
 *  2. the cover [AlbumArtCache] still has for its URL (what its download embedded), when it is a
 *     full-size cover ([SHARP_PX]);
 *  3. the picture embedded in its audio file, when it is a full-size cover;
 *  4. its URL fetched as a download would ([AlbumArtCache.resolveArt]): on a network that isn't
 *     metered, or on any network when the phone has no picture of it at all. A smaller picture
 *     (downloads before Oct 2026 embedded 640px) is not kept while a full-size one is a cheap
 *     fetch away: Now Playing draws the kept copy first, as it does for every song with one;
 *  5. the bigger of the pictures 2 and 3 found, whatever its size.
 *
 * Songs of one album share their URL: the first one's copy is recorded for all of them in the same
 * pass, so one album costs one look. No audio is downloaded again and no row changes but its
 * `album_art_path`, written only while it still holds what the pass looked at.
 *
 * When it runs: at start (every downloaded song: this is also what repairs a cover file that has
 * gone missing or lives in `cacheDir`), then whenever the number of downloaded songs with no cover
 * file changes, which is every download whatever its kind (sync, search, lossless, a swap, an
 * import, a restore...), at most once per [passGapMs]. A song whose cover can't be found now (no
 * connection, no picture) is left for the next start; a recorded cover file that has gone is
 * forgotten, so the song shows its URL online rather than nothing. The start's pass also deletes
 * the kept covers no song records any more ([SWEEP_MIN_AGE_MS]): a song deleted by a sweep that
 * doesn't look at covers leaves its cover behind.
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
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        trackDao: TrackDao,
        store: DownloadedArtStore,
        albumArtCache: AlbumArtCache,
        scaler: EmbedArtScaler,
    ) : this(trackDao, store, DeviceCoverSources(context, albumArtCache, scaler), context.cacheDir)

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

        /** The cover at [url], fetched as a download fetches it; null when that fails. */
        suspend fun fetched(trackId: Long, url: String): ByteArray?
    }

    /** Songs this process looked for a cover for and found none, by id and audio file: not looked at again until the next start. */
    private val misses: MutableSet<Pair<Long, String>> = ConcurrentHashMap.newKeySet()

    private val passLock = Mutex()

    /** Whether a pass over every downloaded song (not only those with no cover file) has run in this process. */
    @Volatile
    private var everyRowDone = false

    /** Runs a pass shortly after start, then after downloads land (see the class doc). Returns at once. */
    fun start(scope: CoroutineScope) {
        val wake = Channel<Unit>(Channel.CONFLATED)
        scope.launch {
            trackDao.observeDownloadedWithoutArtCount().distinctUntilChanged().collect { wake.trySend(Unit) }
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
                delay(passGapMs)
            }
        }
    }

    /** One pass (see the class doc); returns how many songs' cover files it recorded or forgot. */
    suspend fun runPass(): Int = passLock.withLock {
        val everyRow = !everyRowDone
        val written = pass(everyRow)
        if (everyRow) {
            val swept = sweepUnrecorded()
            if (swept > 0) Log.i(TAG, "deleted $swept kept cover(s) no song shows any more")
        }
        everyRowDone = true
        if (written > 0) Log.i(TAG, "kept the covers of $written downloaded song(s) on the phone (every song: $everyRow)")
        written
    }

    /**
     * Deletes the files in [DownloadedArtStore] that no song or playlist records, by name (a
     * cover's name is its content). One written in the last [SWEEP_MIN_AGE_MS] is left: an import
     * saves its cover just before it adds its song.
     */
    private suspend fun sweepUnrecorded(): Int {
        val files = store.dir.listFiles()?.filter { it.isFile }.orEmpty()
        if (files.isEmpty()) return 0
        val recorded = trackDao.artPathsIn(store.dir.name).mapTo(HashSet()) { File(it).name }
        val cutoff = now() - SWEEP_MIN_AGE_MS
        return files.count { it.name !in recorded && it.lastModified() < cutoff && it.delete() }
    }

    private suspend fun pass(everyRow: Boolean): Int {
        // An album's URL -> the copy recorded for the first of its songs this pass.
        val byUrl = HashMap<String, String>()
        val changes = ArrayList<AlbumArtPathChange>()
        var written = 0
        var after = 0L
        while (true) {
            val page = trackDao.downloadedArtAfter(after, PAGE, everyRow)
            if (page.isEmpty()) break
            after = page.last().id
            for (row in page) {
                currentCoroutineContext().ensureActive()
                changeFor(row, byUrl)?.let(changes::add)
            }
            if (changes.size >= FLUSH_EVERY) written += flush(changes)
        }
        return written + flush(changes)
    }

    /** What [row]'s cover file should become, or null to leave it. */
    private suspend fun changeFor(row: DownloadedArtRow, byUrl: MutableMap<String, String>): AlbumArtPathChange? {
        val recorded = row.albumArtPath?.takeIf { it.isNotBlank() }
        // Not a file path (a content:// cover): not ours to judge.
        if (recorded != null && !File(recorded).isAbsolute) return null
        val recordedFile = recorded?.let(::File)?.takeIf { it.isFile && it.length() > 0 }
        // Kept for good already.
        if (recordedFile != null && !isInCache(recordedFile)) return null

        val key = row.id to row.filePath
        if (key in misses) return null
        val url = row.albumArtUrl?.takeIf { it.isNotBlank() }
        val kept = recordedFile?.let(::readOrNull)?.let(store::save)
            ?: url?.let(byUrl::get)
            ?: coverFor(row, url)?.let(store::save)
        if (kept != null) {
            if (url != null) byUrl.putIfAbsent(url, kept)
            return AlbumArtPathChange(row.id, row.albumArtPath, kept)
        }
        misses += key
        // A recorded cover that has gone shows nothing, not even the URL: forget it.
        return if (recorded != null && recordedFile == null) AlbumArtPathChange(row.id, row.albumArtPath, null) else null
    }

    /** Rungs 2 to 5 of the class doc. */
    private suspend fun coverFor(row: DownloadedArtRow, url: String?): ByteArray? {
        val cached = url?.let(sources::cached)?.let { readable(it) }
        if (cached != null && cached.longSidePx >= SHARP_PX) return cached.bytes
        val embedded = sources.embedded(row.filePath)?.let { readable(it) }
        if (embedded != null && embedded.longSidePx >= SHARP_PX) return embedded.bytes
        val onPhone = listOfNotNull(cached, embedded).maxByOrNull { it.longSidePx }
        if (url != null) {
            val network = sources.network()
            val fetch = network == Network.UNMETERED || (network == Network.METERED && onPhone == null)
            if (fetch) sources.fetched(row.id, url)?.let { return it }
        }
        return onPhone?.bytes
    }

    /** [bytes] fitted within the embed size, or null when they aren't a picture that can be read. */
    private suspend fun readable(bytes: ByteArray): EmbedArtScaler.Fitted? = sources.fit(bytes)?.takeIf { it.longSidePx > 0 }

    private suspend fun flush(changes: MutableList<AlbumArtPathChange>): Int {
        if (changes.isEmpty()) return 0
        val written = trackDao.setAlbumArtPaths(changes.toList())
        changes.clear()
        return written
    }

    private fun isInCache(file: File): Boolean {
        val dir = canonical(cacheDir) + File.separator
        return canonical(file).startsWith(dir)
    }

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
    }
}

/** [DownloadedArtKeeper.CoverSources] on the phone. */
internal class DeviceCoverSources(
    private val context: Context,
    private val albumArtCache: AlbumArtCache,
    private val scaler: EmbedArtScaler,
) : DownloadedArtKeeper.CoverSources {

    override fun cached(url: String): ByteArray? = try {
        albumArtCache.cachedArt(url)?.readBytes()?.takeIf { it.isNotEmpty() }
    } catch (e: IOException) {
        null
    }

    override suspend fun embedded(audioPath: String): ByteArray? = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            if (audioPath.startsWith("content://")) {
                retriever.setDataSource(context, Uri.parse(audioPath))
            } else {
                val file = File(audioPath.removePrefix("file://"))
                if (!file.isFile) return@withContext null
                retriever.setDataSource(file.absolutePath)
            }
            retriever.embeddedPicture?.takeIf { it.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // An unreadable file (or a revoked SAF grant): no picture from it.
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    override suspend fun fit(bytes: ByteArray): EmbedArtScaler.Fitted? = scaler.fit(bytes, AlbumArtCache.EMBED_PX)

    override fun network(): DownloadedArtKeeper.Network {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return DownloadedArtKeeper.Network.NONE
        val caps = runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
            ?: return DownloadedArtKeeper.Network.NONE
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return DownloadedArtKeeper.Network.NONE
        return if (MeteredNetwork.isMetered(caps)) DownloadedArtKeeper.Network.METERED else DownloadedArtKeeper.Network.UNMETERED
    }

    override suspend fun fetched(trackId: Long, url: String): ByteArray? = try {
        albumArtCache.resolveArt(Track(id = trackId, title = "", artist = "", albumArtUrl = url))
            ?.readBytes()?.takeIf { it.isNotEmpty() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
}
