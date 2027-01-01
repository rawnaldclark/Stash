package com.stash.data.ytmusic

import com.stash.core.common.TrackCanonical
import com.stash.core.common.splitArtistCredits
import com.stash.core.model.weblink.SongKey
import kotlin.math.abs

/**
 * Whether [found], YouTube Music's answer to the export's search, is the song that was [asked] for. The search nearly always
 * answers with something: a song YouTube Music doesn't have (a SoundCloud edit, a band from round the corner) comes back as
 * somebody else's song of that name, or as another song by the same artist.
 *
 * It is the song when the title (its version aside) and an artist are the same, and it isn't when both are other ones. In
 * between the lengths decide, because one song can go by two names: "Tupac" is "2Pac" there, 米津玄師 is "Kenshi Yonezu" and
 * 봄날 is "Spring Day". A version isn't told apart: a live recording may come back for the studio one.
 *
 * Tried on 1,195 songs on 2026-12-22, with the search the export sends: it turned away 9 of 881 right answers, most of them
 * names in another script whose other release came back, and 145 of 154 wrong ones (82 more hung on a length that isn't known).
 */
internal fun isSongAskedFor(asked: YouTubeExportSong, found: CanonicalMatch): Boolean {
    val title = compareTitles(asked.title, found.title)
    val artist = compareArtists(asked.artist, found.artist)
    return when {
        title == NameMatch.SAME && artist == NameMatch.SAME -> true
        title == NameMatch.DIFFERENT && artist == NameMatch.DIFFERENT -> false
        asked.durationMs > 0 && found.durationSeconds > 0 ->
            abs(asked.durationMs / 1000.0 - found.durationSeconds) <= LENGTH_TOLERANCE_SEC
        else -> title != NameMatch.DIFFERENT && artist != NameMatch.DIFFERENT
    }
}

/** What two names say about each other. [UNREADABLE]: they may be one name in two scripts, or in Chinese's two ways to write. */
private enum class NameMatch { SAME, DIFFERENT, UNREADABLE }

/** The same when most words of either title, without its version part, are in the other: "Starman - 2012 Remaster", "Starman". */
private fun compareTitles(a: String, b: String): NameMatch {
    val bareA = TrackCanonical.version(a).base.ifEmpty { a }
    val bareB = TrackCanonical.version(b).base.ifEmpty { b }
    return nameMatch(shareOfWords(bareA, b) >= MOST || shareOfWords(bareB, a) >= MOST, bareA, bareB)
}

/** The same when one artist of either credit is in the other, whole: "Bob Marley", "Bob Marley & The Wailers". */
private fun compareArtists(a: String, b: String): NameMatch {
    val shared = a.splitArtistCredits().any { shareOfWords(it, b) == 1.0 } || b.splitArtistCredits().any { shareOfWords(it, a) == 1.0 }
    return nameMatch(shared, a, b)
}

/** Only two names in Latin letters can be told to be different ones. */
private fun nameMatch(same: Boolean, a: String, b: String): NameMatch = when {
    same -> NameMatch.SAME
    hasLatinLetters(a) && hasLatinLetters(b) -> NameMatch.DIFFERENT
    else -> NameMatch.UNREADABLE
}

private fun hasLatinLetters(name: String): Boolean = SongKey.fold(name).any { it in 'a'..'z' }

/** How many of [name]'s words are in [other], from 0 to 1. */
private fun shareOfWords(name: String, other: String): Double {
    val words = words(name)
    return if (words.isEmpty()) 0.0 else (words intersect words(other)).size.toDouble() / words.size
}

private fun words(name: String): Set<String> = SongKey.fold(name).split(' ').filterTo(mutableSetOf()) { it.isNotEmpty() }

private const val MOST = 0.6

/** Of the right answers 88 in 100 are within a second of the length Stash has, and 98 within five: other releases differ a bit. */
private const val LENGTH_TOLERANCE_SEC = 5.0
