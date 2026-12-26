package com.stash.feature.library

import com.stash.core.model.Track
import java.math.BigDecimal

/**
 * The FLAC filter's second choice: one sample rate. A rate is in Hz, as a song has it
 * ([Track.sampleRateHz], read from the file itself); null where one is chosen means any.
 *
 * [UNKNOWN_FLAC_RATE] stands for the songs whose file hasn't been read, or can't be. They get a
 * choice of their own, so that the rates together always hold every FLAC: a song that is under
 * "FLAC" but under none of its rates would look lost.
 */
internal const val UNKNOWN_FLAC_RATE = 0

/** This song's rate as the filter sorts it. */
internal val Track.flacRate: Int get() = sampleRateHz?.takeIf { it > 0 } ?: UNKNOWN_FLAC_RATE

/** The rates [flacs] come in, lowest first and [UNKNOWN_FLAC_RATE] last: only these are offered. */
internal fun flacRatesOf(flacs: List<Track>): List<Int> =
    flacs.mapTo(HashSet()) { it.flacRate }.sortedBy { if (it == UNKNOWN_FLAC_RATE) Int.MAX_VALUE else it }

/** A known rate as people write it, "44.1 kHz", and in full: the chips are told apart by their label. */
internal fun flacRateLabel(rateHz: Int): String =
    BigDecimal(rateHz).movePointLeft(3).stripTrailingZeros().toPlainString() + " kHz"
