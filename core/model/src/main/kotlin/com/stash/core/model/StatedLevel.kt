package com.stash.core.model

/**
 * How loud a recording is by the word of the service that streams it: its integrated loudness in LUFS and, where the
 * service says, its highest peak in dBFS. Loudness normalization plays a stream by it, since only files on the phone
 * are measured. It comes with the answer a play asks for anyway: YouTube's player answer, Qobuz's catalog row,
 * Tidal's playback answer.
 *
 * It describes that service's own copy, so it travels with the stream and is never kept for the song: another service's
 * copy of it may be another master.
 */
data class StatedLevel(
    val lufs: Float,
    /** The copy's highest peak, 0 = full scale; null when the service doesn't say. */
    val peakDbfs: Float? = null,
) {
    companion object {
        /** Where YouTube counts its `loudnessDb` from: a song at 0 is as loud as this. */
        private const val YOUTUBE_REFERENCE_LUFS = -14f

        /** Where ReplayGain counts its gain from: a song that needs none is as loud as this. */
        private const val REPLAY_GAIN_REFERENCE_LUFS = -18f

        /** What a recording can be: anything outside is a number that means something else, or nothing. */
        private val BELIEVABLE_LUFS = -60f..0f

        /** What its peak can be: a lossy copy goes a little over full scale, never far. A song is turned down by it, so it counts. */
        private val BELIEVABLE_PEAK_DBFS = -60f..12f

        /**
         * From YouTube's `loudnessDb`, how far a song is over (or, negative, under) its reference. YouTube gives no peak.
         * Null when it says nothing, or nothing believable.
         */
        fun ofYouTube(loudnessDb: Float?): StatedLevel? = of(loudnessDb?.let { YOUTUBE_REFERENCE_LUFS + it }, peakDbfs = null)

        /**
         * From a ReplayGain pair: the gain in dB that would bring the song to the reference, and its peak as a share of
         * full scale (1 = full). Null when there is no gain, nothing believable, or both are 0, which is how a catalog
         * leaves a song it never measured.
         */
        fun ofReplayGain(gainDb: Float?, peak: Float?): StatedLevel? {
            if (gainDb == null || (gainDb == 0f && (peak == null || peak == 0f))) return null
            return of(REPLAY_GAIN_REFERENCE_LUFS - gainDb, peak?.takeIf { it > 0f && it.isFinite() }?.let { 20f * kotlin.math.log10(it) })
        }

        /** [lufs], with [peakDbfs] when a recording can have it, or null when [lufs] is no loudness a recording can have. */
        fun of(lufs: Float?, peakDbfs: Float?): StatedLevel? =
            if (lufs == null || lufs !in BELIEVABLE_LUFS) null else StatedLevel(lufs, peakDbfs?.takeIf { it in BELIEVABLE_PEAK_DBFS })
    }
}
