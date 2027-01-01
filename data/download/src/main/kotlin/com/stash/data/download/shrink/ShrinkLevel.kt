package com.stash.data.download.shrink

import com.stash.core.data.db.dao.ShrinkableTrack
import com.stash.data.download.lossless.FlacRateLimit
import com.stash.data.download.lossless.LosslessQualityTier

/**
 * How small Shrink my library makes the songs, from the gentlest to the smallest. The names are saved (in a song's
 * `shrunk_to` and in a run that goes on after a restart): add, never rename.
 */
enum class ShrinkLevel(
    /** The same limit for new downloads (FLAC quality), where there is one. */
    val tier: LosslessQualityTier?,
) {
    /** Songs above 96 kHz come down to it. */
    KHZ_96(LosslessQualityTier.HI_RES),

    /** Songs above 48 kHz come down to it: what many DACs, and most phones' own output, stop at. */
    KHZ_48(LosslessQualityTier.HI_RES_48),

    /** 16-bit / 44.1 kHz. */
    CD(LosslessQualityTier.CD),

    /** Still FLAC, at no more than 16-bit / 48 kHz, without the bits that are under the music's own noise ([LightFlac]). */
    LIGHT(null),

    /** Opus at 192 kbps. */
    OPUS(null);

    /** What a file that [has] this format becomes; null where there is nothing to do. */
    internal fun goalFor(has: FlacHead, shrunkTo: String?): ShrinkGoal? {
        // Tried before, at this level: whatever it is now is what this level makes of it.
        if (shrunkTo == name) return null
        // A light file's saving is in how its samples are rounded, and any other FLAC pass would undo it.
        if (shrunkTo == LIGHT.name && this != OPUS) return null
        if (shrunkTo == SURROUND && (this == LIGHT || this == OPUS)) return null
        return when (this) {
            KHZ_96, KHZ_48, CD -> FlacRateLimit.targetFor(has.format, tier!!)?.let(ShrinkGoal::Limit)
            // More than two channels would need a mapping of their own in both; such songs stay as they are.
            LIGHT -> if (has.channels > 2) null else ShrinkGoal.Light(lightRate(has.format.rateHz))
            OPUS -> if (has.channels > 2) null else ShrinkGoal.Opus
        }
    }

    companion object {
        /**
         * In a song's `shrunk_to`: its file has more than two channels, which [LIGHT] and [OPUS] leave alone. Only the file
         * says so, so a song is offered for them once, and then no more.
         */
        const val SURROUND = "SURROUND"

        fun of(name: String?): ShrinkLevel? = entries.firstOrNull { it.name == name }

        /** The level that suits a DAC that stops at [maxRateHz]; null when it plays everything there is. */
        fun forDac(maxRateHz: Int): ShrinkLevel? = when {
            maxRateHz < 48_000 -> CD
            maxRateHz < 88_200 -> KHZ_48
            maxRateHz < 176_400 -> KHZ_96
            else -> null
        }

        internal fun lightRate(rateHz: Int): Int = when {
            rateHz <= 48_000 -> rateHz
            rateHz % 44_100 == 0 -> 44_100
            else -> 48_000
        }
    }
}

/** What one song's file is turned into. */
internal sealed interface ShrinkGoal {
    /** The same FLAC at a lower rate or depth. */
    data class Limit(val format: FlacRateLimit.Format) : ShrinkGoal
    data class Light(val rateHz: Int) : ShrinkGoal
    data object Opus : ShrinkGoal
}

/**
 * How big a song will be, before anything is converted. From 74 songs of every kind, each converted at every level
 * (1 January 2027): FLAC's size follows how deep and how wide the recording is far more than its style, so one share
 * per format is within a few percent over a library, though not for each song.
 */
internal object ShrinkEstimate {
    /** A file must lose at least this share of its size, or it is left as it is. */
    const val WORTH_IT = 0.97

    /** The share of its size a song keeps at 96 kHz, 48 kHz, CD and light FLAC. */
    private class Shares(val khz96: Double, val khz48: Double, val cd: Double, val light: Double)

    private val DEEP_44 = Shares(1.0, 1.0, 0.557, 0.383)
    private val DEEP_48 = Shares(1.0, 1.0, 0.496, 0.395)
    private val DEEP_88 = Shares(1.0, 0.541, 0.260, 0.234)
    private val DEEP_96 = Shares(1.0, 0.593, 0.296, 0.235)
    private val DEEP_192 = Shares(0.540, 0.296, 0.163, 0.117)
    private val CD_44 = Shares(1.0, 1.0, 1.0, 0.739)
    private val CD_48 = Shares(1.0, 1.0, 0.93, 0.739)
    private val CD_96 = Shares(1.0, 0.55, 0.51, 0.41)
    private val CD_192 = Shares(0.54, 0.30, 0.28, 0.22)

    private fun sharesOf(rateHz: Int, bits: Int): Shares = if (bits > 16) {
        when {
            rateHz <= 44_100 -> DEEP_44
            rateHz <= 48_000 -> DEEP_48
            rateHz <= 88_200 -> DEEP_88
            rateHz <= 96_000 -> DEEP_96
            else -> DEEP_192
        }
    } else {
        when {
            rateHz <= 44_100 -> CD_44
            rateHz <= 48_000 -> CD_48
            rateHz <= 96_000 -> CD_96
            else -> CD_192
        }
    }

    /** [song]'s size at [level]; null where it would stay as it is. */
    fun after(song: ShrinkableTrack, level: ShrinkLevel): Long? {
        val rate = song.sampleRateHz ?: return null
        val bits = song.bitsPerSample ?: return null
        val size = song.fileSizeBytes.takeIf { it > 0 } ?: return null
        // Two channels are assumed: the few songs with more are left out when their file is read.
        level.goalFor(FlacHead(FlacRateLimit.Format(rate, bits), channels = 2, frames = 0), song.shrunkTo) ?: return null
        val shares = sharesOf(rate, bits)
        val after = when (level) {
            ShrinkLevel.KHZ_96 -> size * shares.khz96
            ShrinkLevel.KHZ_48 -> size * shares.khz48
            ShrinkLevel.CD -> size * shares.cd
            ShrinkLevel.LIGHT -> size * shares.light
            // 192 kbps whatever the song is, and its cover.
            ShrinkLevel.OPUS -> if (song.durationMs > 0) song.durationMs * 24.0 + OPUS_COVER_BYTES else size * 0.2
        }
        return after.toLong().takeIf { it < size * WORTH_IT }
    }

    private const val OPUS_COVER_BYTES = 250_000
}
