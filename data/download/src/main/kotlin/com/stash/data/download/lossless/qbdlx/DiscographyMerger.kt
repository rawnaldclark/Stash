package com.stash.data.download.lossless.qbdlx

import com.stash.core.common.VersionWords
import com.stash.data.download.lossless.qobuz.QobuzCandidateMatcher
import com.stash.data.ytmusic.model.AlbumSummary

/**
 * Gap-fill merge: YouTube stays authoritative. Returns YT's albums plus any
 * Qobuz albums whose (normalized) title YouTube doesn't already have, ordered
 * newest-first. On a title collision the YouTube entry is kept and the Qobuz
 * duplicate dropped — Qobuz only ever ADDS albums YouTube is missing (e.g. My
 * Bloody Valentine's *Loveless*), never replaces one YouTube already lists.
 *
 * One collision is a gap all the same: YouTube often lists an album only as its
 * big reissue ("Badmotorfinger (Super Deluxe Edition)", 47 tracks), and the
 * normalized titles are equal because normalizing drops the brackets. The album
 * itself is then added beside it ([originalOf]), one edition per album.
 *
 * A title YouTube lists on its Singles shelf is no gap either (#755): a Qobuz CD
 * single with bonus tracks passes the album-length check, but YouTube already
 * filed it as a single, so it must not turn up in the Albums row.
 */
object DiscographyMerger {

    /** @param qobuz albums titled with their edition ([titleWithEdition]): the edition is what tells an original from a reissue. */
    fun gapFill(
        yt: List<AlbumSummary>,
        qobuz: List<AlbumSummary>,
        ytSingles: List<AlbumSummary> = emptyList(),
    ): List<AlbumSummary> {
        if (qobuz.isEmpty()) return yt
        val singles = ytSingles.mapTo(HashSet()) { key(it.title) }
        val ytByTitle = yt.groupBy { key(it.title) }
        val qobuzByTitle = qobuz.groupBy { key(it.title) }
        val gaps = qobuz.filter { key(it.title).let { k -> k !in ytByTitle && k !in singles } }
        val originals = ytByTitle.mapNotNull { (title, listed) ->
            if (title.isEmpty() || title in singles) null else originalOf(listed, qobuzByTitle[title].orEmpty())
        }
        if (gaps.isEmpty() && originals.isEmpty()) return yt
        return (yt + gaps + originals).sortedWith(compareByDescending { yearInt(it.year) }) // nulls (Int.MIN) last
    }

    /**
     * The album itself among [offered], when [listed] (YouTube's cards of one title) are all
     * expanded reissues of it; null when YouTube has it, or nobody does. A card marked "(Live)"
     * counts as having it: the catalogue titles the same concert without the mark
     * ("Blues Jam in Chicago, Vol. 2").
     * The plainly titled one wins, else the shortest: for some albums the catalogue's only copy
     * of the original track list is a remaster ("25th Anniversary Remaster", 12 tracks).
     */
    private fun originalOf(listed: List<AlbumSummary>, offered: List<AlbumSummary>): AlbumSummary? {
        if (listed.any { !isExpanded(it.title) && !isAnniversary(it.title) }) return null
        val longest = offered.maxOfOrNull { it.trackCount ?: 0 } ?: return null
        val original = offered
            .filter { !isExpanded(it.title) && !isOtherTake(it.title) }
            // "Anniversary" alone says nothing of the length: only one shorter than another edition is the original's.
            .filter { !isAnniversary(it.title) || (it.trackCount ?: Int.MAX_VALUE) < longest }
            .minWithOrNull(compareBy({ edition(it.title).isNotEmpty() }, { it.trackCount ?: Int.MAX_VALUE }))
            ?: return null
        return original.takeIf { listed.none { card -> edition(card.title) == edition(it.title) } }
    }

    private fun isExpanded(title: String) = EXPANDED.containsMatchIn(edition(title))

    private fun isAnniversary(title: String) = "anniversary" in edition(title)

    /** A concert, remixes, demos, a re-recording: the same name, another record. */
    private fun isOtherTake(title: String) =
        edition(title).let { VersionWords.of(it).isNotEmpty() || OTHER_TAKE.containsMatchIn(it) }

    /** What [title]'s brackets say, lowercased, words only: "super deluxe edition"; empty for a plain title. */
    private fun edition(title: String): String =
        BRACKETS.findAll(title.lowercase()).joinToString(" ") { it.value }.replace(NOT_WORD, " ").trim()

    private fun key(title: String) = QobuzCandidateMatcher.normalize(title)

    /** Parse a 4-digit year out of "1991" or "1991-11-04"; Int.MIN_VALUE when unknown. */
    private fun yearInt(s: String?): Int {
        if (s.isNullOrBlank()) return Int.MIN_VALUE
        return Regex("\\d{4}").find(s)?.value?.toIntOrNull() ?: Int.MIN_VALUE
    }

    private val BRACKETS = Regex("""\([^)]*\)|\[[^]]*]""")
    private val NOT_WORD = Regex("""[^\p{L}\p{N}]+""")

    /** Editions with more on them than the album. Whole phrases: "(And Super Creeps)" is part of a name. */
    private val EXPANDED = Regex(
        """\b(deluxe|expanded|extended|bonus|box ?set|collector s|collectors|(special|limited|legacy|complete) (edition|version))\b""",
    )

    /** Plurals and album-only words [VersionWords] (song titles) has no need of. */
    private val OTHER_TAKE = Regex("""\b(remixes|remixed|mixes|demos|instrumentals|commentary|outtakes)\b""")
}

/**
 * The title with its edition, the way Qobuz's own site shows it: the catalogue keeps the edition
 * in a field of its own, and answers an album and its reissues under one title.
 */
internal fun QbdlxAlbumItem.titleWithEdition(): String {
    val edition = version.orEmpty().filterNot { it in "()[]" }.trim()
    return if (edition.isEmpty() || title.contains(edition, ignoreCase = true)) title else "${title.trim()} ($edition)"
}
