package com.stash.core.media.equalizer

import kotlin.math.roundToInt

/**
 * The volume the listener gave the song whose frames one player's output is given ("This song" in the Sound sheet), as
 * [com.stash.core.media.equalizer.dsp.FloatDspChain] asks for it on every buffer. It has nothing to do with loudness
 * normalization, the equalizer or the volume boost: it works without them, and adds to them.
 *
 * Playback thread; answers from memory at once.
 */
interface SongVolume {
    /** Which play the next frame belongs to: changes only between one play's last frame and the next one's first. */
    fun serial(): Int

    /** How much louder (or, below 0, quieter) that song plays, in dB; 0 as it is. */
    fun db(): Float

    /**
     * Any song has a volume above 0, this one or another: the limiter is in the path then for every song, so its delay
     * doesn't move where a song with one joins a song without.
     */
    fun anyRaised(): Boolean

    companion object {
        /** The most a song can be turned up, and down, in dB: to the ear about twice as loud, and half. */
        const val MAX_DB = 10f

        /** A volume within its range, in whole dB; anything that isn't a number is 0. */
        fun within(db: Float): Int = if (db.isNaN()) 0 else db.coerceIn(-MAX_DB, MAX_DB).roundToInt()

        /** No song has a volume of its own: the previews, and tests. */
        val NONE = object : SongVolume {
            override fun serial() = 0
            override fun db() = 0f
            override fun anyRaised() = false
        }
    }
}
