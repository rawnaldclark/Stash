package com.stash.feature.library

import com.stash.core.data.genre.ArtistGenreIndex
import com.stash.core.data.genre.ArtistGenreKey
import com.stash.core.data.genre.GenreNormalizer
import com.stash.core.data.library.FirstNames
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
 * artist the index has no genre for (not fetched yet, or Last.fm has none) goes under no genre,
 * unless the listener typed that artist (Edit details) and the one the song came with has a genre:
 * the song is still that one's.
 *
 * Every comparison ends in the track id, so the order never depends on the order of [tracks].
 */
internal fun groupTracksByGenre(tracks: List<Track>, index: ArtistGenreIndex): List<GenreSection> {
    if (tracks.isEmpty()) return emptyList()
    // One key and one lookup per distinct credit: a library is thousands of songs by hundreds of artists.
    val artistKeyByCredit = HashMap<String, String>()
    val genreByArtistKey = HashMap<String, String?>()
    fun artistKeyOf(credit: String): String =
        artistKeyByCredit.getOrPut(credit) { ArtistGenreKey.of(credit).lowercase() }

    fun genreOf(credit: String): String? =
        genreByArtistKey.getOrPut(artistKeyOf(credit)) {
            index.genresFor(credit)
                ?.filter { it.genre.isNotBlank() && it.weight.isFinite() && it.weight > 0f }
                ?.maxByOrNull { it.weight }
                ?.genre
        }

    /** Whose genre is [track]'s: its artist's, then the one's it came with if the listener typed another. */
    fun creditsOf(track: Track): List<String> = listOf(track.artist, FirstNames.asItCame(track).artist).distinct()

    val byGenre = HashMap<String, MutableList<Track>>()
    for (track in tracks) {
        val genre = genreOf(track.artist) ?: creditsOf(track).firstNotNullOfOrNull(::genreOf)
        byGenre.getOrPut(genre ?: GenreSection.NO_GENRE_KEY) { ArrayList() }.add(track)
    }

    val inSection = compareBy<Track, String>(alphabeticalOrder) { artistKeyOf(it.artist) }
        .thenBy(alphabeticalOrder) { it.title }
        .thenBy { it.id }
    val sections = byGenre.map { (key, list) ->
        val noGenre = key == GenreSection.NO_GENRE_KEY
        val unaskedArtists = HashSet<String>()
        var checked = false
        if (noGenre) {
            for (track in list) {
                val artists = creditsOf(track).filter { artistKeyOf(it).isNotEmpty() }
                if (artists.isEmpty()) continue // no artist to look up
                val unasked = artists.filterNot(index::isUntaggable)
                if (unasked.isEmpty()) checked = true else unasked.mapTo(unaskedArtists, ::artistKeyOf)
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

/**
 * The artists of [tracks] (by key) that nobody has asked Last.fm about yet, as far as [index] knows: the
 * ones songs show and, where the listener typed another, the ones they came with.
 */
internal fun artistsNotAskedAbout(tracks: List<Track>, index: ArtistGenreIndex): Set<String> {
    val credits = HashSet<String>()
    for (track in tracks) {
        credits += track.artist
        credits += FirstNames.asItCame(track).artist
    }
    return credits.filter { index.genresFor(it) == null && !index.isUntaggable(it) }
        .mapNotNullTo(HashSet<String>()) { credit -> ArtistGenreKey.of(credit).lowercase().ifEmpty { null } }
}
