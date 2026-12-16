package com.stash.core.media.tuning

import com.stash.core.media.streaming.StreamUrl
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.SharedFlow

/**
 * Measures a piece of a song that has no reading yet, before it starts: twenty seconds from inside its file, or
 * from inside its stream. This is [SongReadingBook]'s `piece`.
 *
 * **A file on this phone** (a download the idle pass hasn't reached): the piece is read at once, and the whole
 * file is measured behind it for the row.
 *
 * **A stream**: only once its link is known, and never by asking for one. The link is the one the player
 * itself resolved or looked ahead for ([streamOf], the stream cache); a song whose link isn't known yet is
 * waited for ([streamFound]), so a cold tap is measured between its stream being found and the player having
 * buffered it, and a queued song as soon as the look-ahead has its link. Nothing here makes a resolve, so the
 * look-ahead's rule (never search the shared Tidal server for a song that may not be played) holds.
 *
 * What a stream piece costs: one more connection and about twenty seconds of the song's audio, once per song
 * (the reading is kept). So it is not fetched
 *  - in Download mode (nothing streams),
 *  - while Data saver applies (the switch is on and the network is metered),
 *  - for a hi-res stream on any metered network (its twenty seconds are several megabytes),
 *  - with Tuning off,
 * all of which are asked at the moment of the fetch. And not from a source Stash can't read with a
 * plain request ([PROBE_ORIGINS]).
 */
class SongPieces(
    private val song: suspend (trackId: Long) -> Song?,
    private val streamOf: (trackId: Long) -> StreamUrl?,
    private val streamFound: SharedFlow<Long>,
    private val streamingAllowed: () -> Boolean,
    private val dataSaver: suspend () -> Boolean,
    private val metered: suspend () -> Boolean,
    private val tuningOn: () -> Boolean,
    private val measureFile: suspend (path: String, durationMs: Long?) -> SongReadingBook.Piece?,
    private val measureStream: suspend (url: String, durationMs: Long?) -> SongReadingBook.Piece?,
    private val measureWholeFile: (trackId: Long) -> Unit,
    private val fileExists: (String) -> Boolean = { java.io.File(it).exists() },
) {
    /** What is needed of a library row; null fields for a song without one. */
    class Song(val filePath: String?, val durationMs: Long?)

    suspend fun measure(key: String, fetching: () -> Unit): SongReadingBook.Piece? {
        // A Listen Together override plays another recording than its row's, through a link that is never
        // cached: there is nothing here to read it from. It is measured as it plays.
        val trackId = trackIdOf(key) ?: return null
        if (!tuningOn()) return null
        val row = song(trackId)
        val path = row?.filePath
        if (path != null && fileExists(path)) {
            measureWholeFile(trackId)
            fetching()
            return measureFile(path, row.durationMs)
        }
        // A stream. Wait for the player's own resolve to find its link, however long that is: the song may be
        // the next in the queue, minutes away. (The caller stops following a song others have pushed out.)
        val stream = streamFound
            .onSubscription { emit(trackId) } // look once now, then at each link that is found
            .mapNotNull { found -> if (found == trackId) streamOf(trackId) else null }
            .first()
        if (!tuningOn() || !probeable(stream) || !mayFetch(stream)) return null
        fetching()
        return measureStream(stream.url, stream.songMs ?: row?.durationMs)
    }

    /** Asked at the moment of the fetch: the listener may have changed network or mode since the song was queued. */
    private suspend fun mayFetch(stream: StreamUrl): Boolean = when {
        !streamingAllowed() -> false // Download mode: fully offline
        dataSaver() -> false
        // Twenty seconds of hi-res FLAC is several megabytes: on a metered network that waits for the song
        // itself to play (it is measured as it plays, and exact from its next play).
        isHiRes(stream) && metered() -> false
        else -> true
    }

    companion object {
        fun isHiRes(stream: StreamUrl): Boolean = (stream.sampleRateHz ?: 0) > 48_000 || (stream.bitsPerSample ?: 0) > 16

        /**
         * The sources whose links are plain signed http(s) URLs the player reads with no header of its own, so
         * ffmpeg can read them the same way: Qobuz ("qbdlx") and Tidal (FLAC and AAC, progressive or DASH; the
         * audio is on their CDNs, and a Tidal DASH manifest and its init segment are signed links on the Tidal
         * server that cost no lookup), JioSaavn, SoundCloud, YouTube.
         *
         * Not here, so never measured ahead: add-ons ("addon:…": their streams may only be fetched through the
         * add-on media client), cloud storage ("cloud": needs the account's authorisation), and anything unnamed.
         */
        val PROBE_ORIGINS = setOf("qbdlx", "tidal", "jiosaavn", "soundcloud", "youtube")

        fun probeable(stream: StreamUrl): Boolean =
            stream.origin in PROBE_ORIGINS && !stream.isPreview &&
                (stream.url.startsWith("https://") || stream.url.startsWith("http://"))
    }
}
