package com.stash.core.media.tuning

/**
 * One play of one song on one player, as its output sees it: the frames written from now on are this song's.
 *
 * @param serial counts the player's plays. A seek inside a song, or its output rebuilt under it, is the same play.
 * @param key which song it is ([songKey]); null when the player couldn't say.
 * @param joined true when it follows the previous song with nothing flushed in between (a gapless join, a
 *   repeat): its first frame comes straight after the previous song's last.
 * @param resumed true when the stream starts inside the song, not at its top: after a seek, a restart of the
 *   app, or the song's stream being built again mid-song.
 * @param songId the number the listener's own settings for the song are kept by (its volume): the song they see
 *   playing, also where Listen Together plays the host's recording for it. Null when the player couldn't say.
 */
class SongOnStream(val serial: Int, val key: String?, val joined: Boolean, val resumed: Boolean = false, val songId: Long? = null)

/**
 * The name a song's tuning is kept and looked up by.
 *
 * A song's media id is its library row's id (or a made-up one with no row: a search or radio result, see
 * `TrackActionsDelegate`), and that names its recording. Listen Together's override items are the exception
 * ([com.stash.core.media.streaming.withRowOverride]): they carry the listener's row id but play the host's
 * recording, which the row's reading doesn't describe. Those are named by the recording they play, and never
 * read or write the row.
 */
fun songKey(mediaId: String?, overridesRow: Boolean, youtubeId: String?, isrc: String?): String? {
    if (mediaId.isNullOrBlank()) return null
    if (!overridesRow) return mediaId
    val recording = youtubeId?.takeIf { it.isNotBlank() }?.let { "yt:$it" } ?: isrc?.takeIf { it.isNotBlank() }?.let { "isrc:$it" }
    return recording?.let { OVERRIDE_KEY_PREFIX + it }
}

/** Starts the [songKey] of a Listen Together override item. */
const val OVERRIDE_KEY_PREFIX = "pin:"

/** The library row a [songKey] reads and writes, or null: an override item, or a media id that isn't a number. */
fun trackIdOf(key: String?): Long? = key?.toLongOrNull()?.takeIf { it != 0L }

/**
 * Which song the frames a player writes belong to, to the frame.
 *
 * The player reads ahead: its renderer takes the next song's stream while the current one still plays, and only
 * some time later hands the next song's first decoded buffer to the audio sink. ExoPlayer tells the app about the
 * change later still, when that buffer is heard (`onMediaItemTransition`, on the main thread). Tuning needs to know
 * at the sink, before the first frame is written, so it listens there:
 *
 *  - [onStreamRead] when the renderer is given a song's stream (with the stream's time offset, which names it),
 *  - [onOutputStream] when the renderer tells the sink the next buffers belong to the stream at that offset
 *    (`AudioSink.setOutputStreamOffsetUs`: after the previous stream's last buffer, before this one's first),
 *  - [onFlush] when the sink is emptied (a seek, a skip, a stop) and [onBuffer] when audio is handed to it,
 *    which between them say whether a new stream joins the last one or starts fresh.
 *
 * All of them run on the player's playback thread. [current] is read there too (the output stage), and from
 * anywhere for the log.
 */
class SongStreams {
    private class Read(val offsetUs: Long, val key: String?, val resumed: Boolean, val songId: Long?)

    /** Streams the renderer holds, oldest first: read, and not yet all written. */
    private val read = ArrayDeque<Read>()

    /** Nothing of the previous stream is on its way to the listener: the sink was emptied since it last took audio. */
    private var flushed = true

    @Volatile var current: SongOnStream = SongOnStream(serial = 0, key = null, joined = false)
        private set

    /**
     * The renderer was given the stream of [key] at [offsetUs]. [fresh]: it had no stream before (it was just
     * enabled: the first song, or the song after a seek), so anything read earlier is gone. [resumed]: the
     * stream starts inside the song ([SongOnStream.resumed]).
     */
    fun onStreamRead(offsetUs: Long, key: String?, fresh: Boolean, resumed: Boolean = false, songId: Long? = null) {
        if (fresh) read.clear()
        read.addLast(Read(offsetUs, key, resumed, songId))
        // A renderer that never tells the sink (none does today) must not grow this for ever.
        while (read.size > MAX_READ_AHEAD) read.removeFirst()
    }

    /** The buffers handed to the sink from now on are the stream's at [offsetUs]. */
    fun onOutputStream(offsetUs: Long) {
        // The newest stream read at that offset: after a seek the offsets start over.
        val at = read.indexOfLast { it.offsetUs == offsetUs }
        val stream = if (at >= 0) read[at] else null
        // Everything read before it has been written out (or dropped by a seek).
        repeat(at) { read.removeFirst() }
        current = SongOnStream(current.serial + 1, stream?.key, joined = !flushed, resumed = stream?.resumed ?: false, songId = stream?.songId)
    }

    /**
     * The renderer's position was reset (a seek) without it being disabled. When it had read ahead into later
     * streams, the one it reads now is the last of them, and it doesn't tell the sink (Media3 1.9.2,
     * `MediaCodecRenderer.onPositionReset`; ExoPlayer disables a renderer that reads ahead before it seeks, so
     * this is a guard, not a path taken today).
     */
    fun onPositionReset() {
        if (read.size <= 1) return
        val last = read.last()
        read.clear()
        read.addLast(last)
        current = SongOnStream(current.serial + 1, last.key, joined = false, resumed = true, songId = last.songId)
    }

    /** The sink was emptied: what comes next doesn't follow on from what was playing. */
    fun onFlush() {
        flushed = true
    }

    /** Audio was handed to the sink. */
    fun onBuffer() {
        flushed = false
    }

    private companion object {
        const val MAX_READ_AHEAD = 16
    }
}
