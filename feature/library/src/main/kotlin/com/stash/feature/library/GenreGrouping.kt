package com.stash.feature.library

import com.stash.core.data.genre.ArtistGenreIndex
import com.stash.core.data.genre.ArtistGenreKey
import com.stash.core.data.genre.GenreNormalizer
import com.stash.core.model.Track

/**
 * One genre's songs under [SortOrder.GENRE].
 *
 * @property key the canonical genre ("hip-hop"), or [NO_GENRE_KEY] for the songs whose artist has
 *   no genre (yet). Stable, so it is the lazy list's key for the header.
 * @property name the display name ("Hip-Hop"); null for the no-genre section, whose text the
 *   screen supplies from a string resource.
 * @property artistsLookingUp no-genre section only: how many of its artists Last.fm has not been
 *   asked about yet (or whose request failed and will be retried). They will move when it answers.
 * @property hasCheckedWithoutGenre no-genre section only: some of its artists were asked and
 *   Last.fm has no genre for them, so they stay.
 */
data class GenreSection(
    val key: String,
    val name: String?,
    val tracks: List<Track>,
    val artistsLookingUp: Int = 0,
    val hasCheckedWithoutGenre: Boolean = false,
) {
    val isNoGenre: Boolean get() = key == NO_GENRE_KEY

    /** Explanatory lines under the header: "still looking up" and/or "Last.fm has none" (0..2). */
    val noteCount: Int get() = if (!isNoGenre) 0 else (if (artistsLookingUp > 0) 1 else 0) + (if (hasCheckedWithoutGenre) 1 else 0)

    companion object {
        /** Not a possible genre key: [com.stash.core.data.genre.GenreNormalizer] keys are non-blank. */
        const val NO_GENRE_KEY = ""
    }
}

/**
 * Cuts [tracks] into genre sections: sections A-Z by display name, the no-genre section last; in a
 * section, by artist then title. Pure list work (run it off the main thread).
 *
 * A song's genre is its primary artist's strongest genre in [index] ([ArtistGenreKey] rule: the
 * first act of the credit, "feat." cut off, matched without case, the same key `artist_genres` and
 * Top genres use). The strongest is the highest weight; on equal weights the first stored. An
 * artist the index has no genre for (not fetched yet, or Last.fm has none) goes under no genre.
 *
 * Every comparison ends in the track id, so the order never depends on the order of [tracks].
 */
internal fun groupTracksByGenre(tracks: List<Track>, index: ArtistGenreIndex): List<GenreSection> {
    if (tracks.isEmpty()) return emptyList()
    // One key and one lookup per distinct credit: a library is thousands of songs by hundreds of artists.
    val artistKeyByCredit = HashMap<String, String>()
    val genreByArtistKey = HashMap<String, String?>()
    fun artistKeyOf(track: Track): String =
        artistKeyByCredit.getOrPut(track.artist) { ArtistGenreKey.of(track.artist).lowercase() }

    fun genreOf(track: Track): String? {
        val artistKey = artistKeyOf(track)
        return genreByArtistKey.getOrPut(artistKey) {
            index.genresFor(track.artist)
                ?.filter { it.genre.isNotBlank() && it.weight.isFinite() && it.weight > 0f }
                ?.maxByOrNull { it.weight }
                ?.genre
        }
    }

    val byGenre = HashMap<String, MutableList<Track>>()
    for (track in tracks) byGenre.getOrPut(genreOf(track) ?: GenreSection.NO_GENRE_KEY) { ArrayList() }.add(track)

    val inSection = compareBy<Track, String>(alphabeticalOrder) { artistKeyOf(it) }
        .thenBy(alphabeticalOrder) { it.title }
        .thenBy { it.id }
    val sections = byGenre.map { (key, list) ->
        val noGenre = key == GenreSection.NO_GENRE_KEY
        val unaskedArtists = HashSet<String>()
        var checked = false
        if (noGenre) {
            for (track in list) {
                val artistKey = artistKeyOf(track)
                if (artistKey.isEmpty()) continue // no artist to look up
                if (index.isUntaggable(track.artist)) checked = true else unaskedArtists += artistKey
            }
        }
        GenreSection(
            key = key,
            name = if (noGenre) null else GenreNormalizer.displayName(key),
            tracks = list.sortedWith(inSection),
            artistsLookingUp = unaskedArtists.size,
            hasCheckedWithoutGenre = checked,
        )
    }
    return sections.sortedWith(
        compareBy<GenreSection> { it.isNoGenre }
            .thenBy(alphabeticalOrder) { it.name.orEmpty() }
            .thenBy { it.key },
    )
}
