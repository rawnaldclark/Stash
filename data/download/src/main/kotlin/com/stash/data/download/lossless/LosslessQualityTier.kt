package com.stash.data.download.lossless

/**
 * User-selectable lossless quality tier. Maps directly to Qobuz's integer
 * `format_id` codes used by both squid.wtf and kennyy.com.br proxies.
 *
 * The catalog API may legitimately return a lower tier than requested when
 * the upstream master doesn't exist at the requested resolution (e.g. asking
 * for `MAX` (24/192) on a track Qobuz only has at CD quality returns 16/44.1).
 * That's why the v0.9.11 design persists the *delivered* bit-depth/sample-rate
 * read from the file (via `AudioDurationExtractor`), not the requested tier.
 *
 * For a DOWNLOAD a tier the listener picked is also a ceiling on the sample rate ([maxRateHz]), so
 * that they can match it to what their DAC plays: a source that answers above it is asked for the
 * song's CD version, which every DAC takes ([holds]). The default tier, which nobody picked, is no
 * ceiling ([LosslessSourcePreferences.rateCeiling]). And it is a preference, not a condition: a song
 * that exists above it only is still downloaded, as a song at the wrong rate beats no song. Streaming
 * has no such second question (it would cost every hi-res song's start another round trip), and
 * its pickers leave [HI_RES_48] out.
 *
 * The names are what is saved, and the order is by quality (`tier > CD`): add, never rename.
 *
 * `MP3_320 (5)` is intentionally excluded — this enum governs the lossless
 * picker only; the lossy/yt-dlp path is governed by `core.model.QualityTier`.
 */
enum class LosslessQualityTier(
    /** Qobuz `format_id` code passed to `apiClient.getFileUrl(...)`. */
    val qobuzCode: Int,
    /** Human-readable label for the Settings radio row. */
    val displayLabel: String,
    /** Approximate file size for a 4-minute track at this tier. */
    val sizeHint: String,
    /** The highest sample rate a download at this tier should have, in Hz. */
    val maxRateHz: Int,
) {
    /**
     * The lowest lossless tier. Data saver doesn't stream it: where Data saver applies (a metered
     * network) the lossless rungs step aside for lossy streams. It is only the floor
     * `StreamQualityPolicy.streamingTier` reports then, for anything that still asks.
     */
    CD(qobuzCode = 6, displayLabel = "CD (16-bit/44.1 kHz)", sizeHint = "~28 MB / 4 min", maxRateHz = 44_100),

    /**
     * 24-bit, but no higher than 48 kHz: for a DAC (or a phone's own output) that stops there.
     * Qobuz has no code of its own for it: 7 is "24-bit, up to 96 kHz".
     */
    HI_RES_48(qobuzCode = 7, displayLabel = "Hi-Res 48 (24-bit/48 kHz)", sizeHint = "~40 MB / 4 min", maxRateHz = 48_000),
    HI_RES(qobuzCode = 7, displayLabel = "Hi-Res (24-bit/96 kHz)", sizeHint = "~70 MB / 4 min", maxRateHz = 96_000),
    MAX(qobuzCode = 27, displayLabel = "Max (24-bit/192 kHz)", sizeHint = "~140 MB / 4 min", maxRateHz = 192_000);

    /**
     * Whether a file at [rateHz] is within this tier. Unknown (0) is: there is nothing to go by.
     * So is anything at CD, the lowest there is to ask for: a master that exists at 48 kHz only
     * comes at 48 kHz whatever is asked.
     */
    fun holds(rateHz: Int): Boolean = this == CD || this == MAX || rateHz <= maxRateHz

    companion object {
        /** The best tier a DAC that stops at [dacMaxRateHz] plays without resampling. */
        fun forDac(dacMaxRateHz: Int): LosslessQualityTier = entries.lastOrNull { it.maxRateHz <= dacMaxRateHz } ?: CD
    }
}
