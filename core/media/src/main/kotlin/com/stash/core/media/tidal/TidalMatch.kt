package com.stash.core.media.tidal

import com.stash.core.common.TrackCanonical
import com.stash.core.common.foldCase
import com.stash.core.common.splitArtistCredits
import com.stash.core.data.library.SameSongRule
import kotlin.math.abs

/** Whether what the Tidal app started is the song Stash asked for. */
internal object TidalMatch {
    /**
     * The same song and version by its words ([TrackCanonical.sameVersion]), by an artist of the song, and of the same length
     * ([SameSongRule.lengthsAgree]; a live or extended take with no word saying so shows there). Another release of the same
     * recording is the same song.
     *
     * @param lengthIsTheSongs false for a length that may be a music video's: then only a gross gap counts, as in the catalog
     *   matcher ([com.stash.data.download.lossless.qobuz.QobuzCandidateMatcher]).
     */
    fun isSong(title: String, artist: String, durationMs: Long, playing: TidalNow, lengthIsTheSongs: Boolean = true): Boolean {
        val theirs = playing.title ?: return false
        if (!TrackCanonical.sameVersion(title, theirs)) return false
        if (!SameSongRule.lengthsAgree(durationMs, playing.durationMs) &&
            (lengthIsTheSongs || abs(durationMs - playing.durationMs) >= durationMs * VIDEO_DRIFT_OK)
        ) {
            return false
        }
        val asked = names(artist)
        val got = names(playing.artist.orEmpty())
        return asked.isEmpty() || got.any { it in asked }
    }

    private fun names(artist: String): Set<String> =
        (artist.splitArtistCredits() + artist).map { name(it) }.filter { it.isNotEmpty() }.toSet()

    /** "The xx" and "xx", "Beyoncé" and "Beyonce" are one name. */
    private fun name(s: String): String = foldCase(
        java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replace(MARKS, ""),
    ).removePrefix("the ").filter { it.isLetterOrDigit() }

    private const val VIDEO_DRIFT_OK = 0.40
    private val MARKS = Regex("\\p{M}+")
}
