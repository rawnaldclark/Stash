package com.stash.data.download.lossless.soulseek

import java.text.Normalizer
import kotlin.math.abs

/** One FLAC a peer offered in a search. */
data class SoulseekFile(
    val username: String,
    /** Full remote path, backslash separated, exactly as the peer sent it (needed to request it). */
    val path: String,
    val size: Long,
    val durationSeconds: Long?,
    val sampleRateHz: Long?,
    val bitDepth: Long?,
    val freeSlot: Boolean,
    val queueLength: Long,
    val speed: Long,
)

/**
 * Picks the files that are the asked-for song. Soulseek has no catalog: all there is to go on is
 * the path somebody gave the file, and sometimes its length. So this is strict, a miss being far
 * better than a wrong song in the library.
 */
object SoulseekMatcher {
    private val VERSION_WORDS = setOf(
        "live", "remix", "instrumental", "karaoke", "acapella", "acoustic", "demo", "cover",
        "nightcore", "sped", "slowed", "edit", "mix", "remaster", "remastered",
    )
    /** A different recording. "remaster" and "mix" alone are not (folder names carry them). */
    private val OTHER_RECORDING = VERSION_WORDS - setOf("remaster", "remastered", "mix", "edit")

    private const val DURATION_TOLERANCE_S = 4L
    private const val MIN_BYTES = 1_000_000L

    fun words(s: String): List<String> = Normalizer.normalize(s, Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")
        .lowercase()
        .replace(Regex("['’]"), "")
        .split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { it.isNotEmpty() }

    /** The title without "(feat. ...)" and "- 2011 Remaster" style tails. */
    fun coreTitle(title: String): String = title
        .replace(Regex("[(\\[][^)\\]]*[)\\]]"), " ")
        .substringBefore(" - ")
        .trim()
        .ifEmpty { title }

    fun searchTerm(artist: String, title: String): String =
        (words(artist.substringBefore(",")) + words(coreTitle(title))).joinToString(" ")

    /** 0 when [file] is not this song, otherwise 0.75 (name only) or 0.9 (name and length). */
    fun confidence(artist: String, title: String, durationMs: Long?, file: SoulseekFile): Float {
        if (!file.path.endsWith(".flac", ignoreCase = true) || file.size < MIN_BYTES) return 0f
        val parts = file.path.split('\\')
        val name = words(parts.last().dropLast(5)).toSet()
        val all = words(parts.takeLast(3).joinToString(" ")).toSet()

        val wantTitle = words(coreTitle(title))
        val wantArtist = words(artist.substringBefore(","))
        if (wantTitle.isEmpty() || wantArtist.isEmpty()) return 0f
        if (!name.containsAll(wantTitle) || !all.containsAll(wantArtist)) return 0f

        val asked = words(title).toSet()
        if (name.any { it in OTHER_RECORDING && it !in asked && it !in wantArtist }) return 0f
        if (asked.any { it in OTHER_RECORDING && it !in name }) return 0f

        val want = durationMs?.takeIf { it > 0 }?.let { it / 1000 }
        val got = file.durationSeconds
        return when {
            want == null || got == null -> 0.75f
            abs(want - got) <= DURATION_TOLERANCE_S -> 0.9f
            else -> 0f
        }
    }

    /** Matching files, best first, one per peer. [cdOnly] leaves out anything above 16-bit/48 kHz. */
    fun rank(
        artist: String,
        title: String,
        durationMs: Long?,
        files: List<SoulseekFile>,
        cdOnly: Boolean,
    ): List<Pair<SoulseekFile, Float>> = files
        .filter { !cdOnly || ((it.bitDepth ?: 16) <= 16 && (it.sampleRateHz ?: 44_100) <= 48_000) }
        .map { it to confidence(artist, title, durationMs, it) }
        .filter { it.second > 0f }
        .sortedWith(
            compareByDescending<Pair<SoulseekFile, Float>> { it.second }
                .thenByDescending { it.first.freeSlot }
                .thenBy { it.first.queueLength }
                .thenByDescending { if (cdOnly) 0L else it.first.bitDepth ?: 16L }
                .thenByDescending { it.first.speed },
        )
        .distinctBy { it.first.username }
}
