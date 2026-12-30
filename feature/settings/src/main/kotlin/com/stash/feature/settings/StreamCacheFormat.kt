package com.stash.feature.settings

import com.stash.core.data.prefs.StreamCacheLimitPreference
import java.util.Locale
import kotlin.math.roundToInt

private const val MB = 1024L * 1024

/** "412 MB", "1.5 GB", "10 GB": whole MB under a GB, one decimal above (a trailing ".0" dropped). */
internal fun formatCacheSize(bytes: Long, locale: Locale = Locale.getDefault()): String {
    val mb = bytes / MB
    if (mb < 1000) return "$mb MB"
    val gb = bytes.toDouble() / (1024 * MB)
    val tenths = Math.round(gb * 10)
    return if (gb >= 10 || tenths % 10 == 0L) {
        "${Math.round(gb)} GB"
    } else {
        String.format(locale, "%.1f GB", tenths / 10.0)
    }
}

/** A slider stop's label: [formatCacheSize] of its size. */
internal fun stopLabel(mb: Long, locale: Locale = Locale.getDefault()): String = formatCacheSize(mb * MB, locale)

/**
 * A rough count of songs a cache of [limitMb] holds, at about 5 MB a song (a typical compressed stream).
 * An estimate for the card's "room for about N songs", not a promise: lossless songs are several times bigger.
 */
internal fun songsRoom(limitMb: Long): Int = when (limitMb) {
    250L -> 50
    500L -> 100
    1024L -> 210
    2048L -> 420
    5120L -> 1000
    10240L -> 2100
    else -> (limitMb / 5).toInt()
}

/**
 * The limit at a slider [position]: the nearest stop, not the one below. The slider works its stops out from pixels, so a stop
 * can come as 1.9999999, and dropping the decimals made that the stop before it: on some widths 1 GB couldn't be picked.
 */
internal fun stopAt(position: Float): Long =
    StreamCacheLimitPreference.STOPS_MB[position.roundToInt().coerceIn(0, StreamCacheLimitPreference.STOPS_MB.lastIndex)]

/** The slider position (0..5) of a saved limit; an unknown value reads as the default stop. */
internal fun stopIndex(limitMb: Long): Int =
    StreamCacheLimitPreference.STOPS_MB.indexOf(limitMb).takeIf { it >= 0 }
        ?: StreamCacheLimitPreference.STOPS_MB.indexOf(StreamCacheLimitPreference.DEFAULT_MB)
