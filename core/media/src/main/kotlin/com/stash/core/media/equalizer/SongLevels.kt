package com.stash.core.media.equalizer

import com.stash.core.media.tuning.SongStreams
import com.stash.core.media.tuning.trackIdOf
import com.stash.core.model.StatedLevel

/** What a file on the phone was measured at (its library row). */
data class MeasuredLevel(val lufs: Float?, val peakDbfs: Float?)

/**
 * A song's loudness gain: [db], and whether it is the word of its stream's service ([stated]) or our own measurement of
 * its file. The first counts only while the listener has streamed songs evened out ([LoudnessState.streams]).
 */
data class SongGain(val db: Float, val stated: Boolean = false) {
    /** What the song plays at, with streamed songs evened out or not ([streams]). */
    fun heardDb(streams: Boolean): Float = if (stated && !streams) 0f else db
}

/** Where a starting song's loudness gain comes from ([SongLevelHold]). */
fun interface SongLevels {
    /**
     * The gain for the song named [key] ([com.stash.core.media.tuning.songKey]) as it stands now, 0 dB for one that
     * nobody measured; null while its library row is still being read, or for a key this doesn't know. Called on a
     * playback thread: answers from memory.
     */
    fun gain(key: String): SongGain?
}

/**
 * The gain for a stream its service says is this loud, by the rules of [computeGain]. A service that gives no peak
 * (YouTube) is taken to reach full scale, as a mastered song's copy does: such a stream is turned down to the target
 * but never up, since nothing says how much room is above it.
 */
fun computeGain(level: StatedLevel): Float = computeGain(level.lufs, level.peakDbfs ?: 0f)

/**
 * How loud the songs that are playing or about to are, in memory, so that a song's first frame finds its gain.
 *
 * A song's own measurement ([row]: a file on the phone was decoded whole) always wins. Without one, a stream has what
 * its service said of it ([heard]), and that gain is marked so ([SongGain.stated]): it is heard only while the listener
 * has streamed songs evened out. A file nobody measured yet has nothing, whatever a stream of it said before: it may be
 * another copy.
 *
 * The playback service reads the rows of the playing song and the next one ahead of time ([read]), and tells each
 * stream as the player opens it.
 *
 * @param row the measurement on a song's library row; null when it has no row.
 */
class SongLevelBook(
    private val log: (String) -> Unit = {},
    private val row: suspend (trackId: Long) -> MeasuredLevel?,
) : SongLevels {

    private val lock = Any()
    private val rows = lru<MeasuredLevel>()
    private val streams = lru<StatedLevel>()

    /** Reads the row of [trackId], again when it was read before: its file may have been measured since. False when it has none. */
    suspend fun read(trackId: Long): Boolean {
        val read = row(trackId)
        synchronized(lock) { rows[trackId] = read ?: NO_ROW }
        return read != null
    }

    /** Whether the stream opened for [trackId] says how loud it is. */
    fun isStated(trackId: Long): Boolean = synchronized(lock) { streams.containsKey(trackId) }

    /**
     * What the player opened for [trackId]: a stream whose service says it is [level] loud, or null for one that says
     * nothing and for a file on the phone. Any thread.
     */
    fun heard(trackId: Long, level: StatedLevel?) {
        val before = synchronized(lock) { if (level == null) streams.remove(trackId) else streams.put(trackId, level) }
        if (level != null && level != before) log("the stream of track $trackId says ${level.lufs} LUFS, peak ${level.peakDbfs ?: "not said"}")
    }

    override fun gain(key: String): SongGain? {
        val trackId = trackIdOf(key) ?: return null
        val (measured, stated) = synchronized(lock) { (rows[trackId] ?: return null) to streams[trackId] }
        val own = measured.lufs?.takeUnless { it.isNaN() }
        return when {
            own != null -> SongGain(computeGain(own, measured.peakDbfs))
            stated != null -> SongGain(computeGain(stated), stated = true)
            else -> NO_GAIN
        }
    }

    private fun <V> lru() = object : LinkedHashMap<Long, V>(16, 0.75f, /* accessOrder = */ true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, V>): Boolean = size > MAX_SONGS
    }

    private companion object {
        /** The playing song and the next on two players, and the ones just played. */
        const val MAX_SONGS = 64

        val NO_ROW = MeasuredLevel(null, null)
        val NO_GAIN = SongGain(0f)
    }
}

/**
 * The gain of the song a player plays, taken at its first frame and held to its last: a song never gets louder or
 * quieter while it plays because something was learned about it (its file was measured, its stream was looked up again).
 * What is learned meanwhile counts from its next play. One per player, as [com.stash.core.media.tuning.SongShiftHold]
 * is for Tuning, whose rules these are: a seek inside the song, or its output built again, is the same play.
 *
 * While the song's row is still being read there is no answer yet, and the first one that comes is held.
 *
 * What the listener switches is heard at once, under a playing song too: evening out streamed songs is asked for on
 * every call ([gainDb]) and only decides whether a stated gain counts.
 */
class SongLevelHold(
    private val songs: SongStreams,
    /** Set once by the playback service; null for the previews, which play a stream as it is. */
    @Volatile var levels: SongLevels? = null,
) {
    private class Held(val serial: Int, val key: String?, val gain: SongGain)

    @Volatile private var held: Held? = null

    /**
     * The gain in dB for the frames written next, or null when nothing is known of their song. With [streams] off a song
     * that has only its service's word plays at 0 dB, as it is. Playback thread only.
     */
    fun gainDb(streams: Boolean): Float? = gain()?.heardDb(streams)

    private fun gain(): SongGain? {
        val levels = levels ?: return null
        val song = songs.current
        held?.let { last ->
            if (last.serial == song.serial) return last.gain
            if (song.resumed && !song.joined && song.key != null && song.key == last.key) {
                held = Held(song.serial, last.key, last.gain)
                return last.gain
            }
        }
        val gain = song.key?.let(levels::gain) ?: return null
        held = Held(song.serial, song.key, gain)
        return gain
    }
}
