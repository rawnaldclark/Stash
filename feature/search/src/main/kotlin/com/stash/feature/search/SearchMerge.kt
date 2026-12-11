package com.stash.feature.search

import com.stash.core.common.ArtUrlUpgrader
import com.stash.data.ytmusic.model.AlbumSource
import com.stash.data.ytmusic.model.AlbumSummary
import com.stash.data.ytmusic.model.ArtistSummary
import com.stash.data.ytmusic.model.MusicVideoType
import com.stash.data.ytmusic.model.SearchAllResults
import com.stash.data.ytmusic.model.SearchResultSection
import com.stash.data.ytmusic.model.TopResultItem
import com.stash.data.ytmusic.model.TrackSummary

/**
 * The Search tab's sections, put together from what each source answered: YouTube Music's
 * unfiltered search (the top card, artists, albums, and rows of any kind), its songs-filtered
 * search (catalogue songs, with album and length), its albums-filtered search (the albums the
 * unfiltered shelf leaves out), and Qobuz's album search. Pure: the
 * ViewModel calls it again as each answer lands. A source that didn't answer (or wasn't asked)
 * is null; what it would have filled is simply left out.
 *
 *  - **Top**: YouTube's card, unless it is somebody's upload or a podcast episode: then it is
 *    one more upload in Songs, and no upload sits above a catalogue song.
 *  - **Songs** ([SONGS_SHOWN] rows, as before): the filtered search's songs first; the
 *    unfiltered rows only fill what is left: songs, then music videos (a frame of the video
 *    for a picture), then uploads and episodes. Each group is ranked ([SearchRanking]) on its own.
 *  - **Artists**: YouTube's, ranked by their names; only those the search is about stay
 *    ([trimArtists]), and with none left there is no Artists row.
 *  - **Albums**: YouTube's top card when it is an album, then its Albums, then the filtered
 *    search's albums that are not the same release, then Qobuz's; the same
 *    album from both catalogs once, as YouTube's (it can be downloaded and previewed). Ranked;
 *    when an album has every typed word, those with fewer than half of them are left out,
 *    except the other albums of that album's artist ([trimAlbums]).
 */
internal object SearchMerge {

    /** Song rows shown, as the Search tab always has. */
    const val SONGS_SHOWN = 4

    fun sections(
        typed: String,
        youtube: SearchAllResults?,
        songs: List<TrackSummary>?,
        qobuzAlbums: List<AlbumSummary>?,
        filteredAlbums: List<AlbumSummary>? = null,
    ): List<SearchResultSection> {
        val query = SearchRanking.query(typed)
        val ytSections = youtube?.sections.orEmpty()
        val top = ytSections.firstNotNullOfOrNull { it as? SearchResultSection.Top }
        val demotedTop = (top?.item as? TopResultItem.TrackTop)?.track?.takeIf(::isUploadOrEpisode)
        val ytRows = ytSections.filterIsInstance<SearchResultSection.Songs>().flatMap { it.tracks }
        val ytArtists = ytSections.filterIsInstance<SearchResultSection.Artists>().flatMap { it.artists }
        val shelfAlbums = listOfNotNull(youtube?.topAlbum) +
            ytSections.filterIsInstance<SearchResultSection.Albums>().flatMap { it.albums }
        // The albums-filtered search's extras: those the card and shelf don't already list.
        val ytAlbums = shelfAlbums.distinctBy { it.id }.let { kept ->
            kept + filteredAlbums.orEmpty().distinctBy { it.id }.filter { extra ->
                kept.none { it.id == extra.id || sameRelease(it, extra) }
            }
        }

        val songRows = songs(query, songs.orEmpty(), ytRows + listOfNotNull(demotedTop))
        val albums = albums(query, ytAlbums, qobuzAlbums.orEmpty())
        val shownTop = top?.takeIf { demotedTop == null }
        val artists = trimArtists(
            query,
            ranked = SearchRanking.rank(ytArtists.distinctBy { it.id }) { artistMatch(query, it) },
            topArtistId = (shownTop?.item as? TopResultItem.ArtistTop)?.artist?.id,
            answeringSongs = songRows + listOfNotNull((shownTop?.item as? TopResultItem.TrackTop)?.track),
            answeringAlbums = albums,
        )

        return buildList {
            if (top != null && demotedTop == null) add(top)
            if (songRows.isNotEmpty()) add(SearchResultSection.Songs(songRows))
            if (artists.isNotEmpty()) add(SearchResultSection.Artists(artists))
            if (albums.isNotEmpty()) add(SearchResultSection.Albums(albums))
        }
    }

    /**
     * The Songs rows: [catalogue] (the filtered search), then the [other] rows that are songs,
     * then music videos (a frame of the video for a picture), then uploads and episodes; each
     * group ranked, one row per video id, [SONGS_SHOWN] in all.
     */
    private fun songs(query: SearchRanking.Query, catalogue: List<TrackSummary>, other: List<TrackSummary>): List<TrackSummary> {
        val (catalogueUploads, catalogueSongs) = catalogue.partition(::isUploadOrEpisode)
        val (uploads, notUploads) = other.partition(::isUploadOrEpisode)
        val (videos, fillers) = notUploads.partition(::isLesserRow)
        return listOf(catalogueSongs, fillers, videos, catalogueUploads + uploads)
            .flatMap { group -> SearchRanking.rank(group) { songMatch(query, it) } }
            .distinctBy { it.videoId }
            .take(SONGS_SHOWN)
    }

    private fun albums(query: SearchRanking.Query, youtube: List<AlbumSummary>, qobuz: List<AlbumSummary>): List<AlbumSummary> {
        val kept = youtube.distinctBy { it.id }.toMutableList()
        for (album in qobuz) {
            // A Qobuz album YouTube also lists shows as YouTube's; Qobuz's own repeats (the
            // hi-res and CD copies of one release, titled alike) show once.
            val copy = kept.any { if (it.source == AlbumSource.QOBUZ) sameQobuzRelease(it, album) else sameRelease(it, album) }
            if (!copy) kept += album
        }
        val ranked = SearchRanking.rank(kept) { albumMatch(query, it) }
        return trimAlbums(query, ranked)
    }

    /**
     * The owner's cut, with one exception. When an album has every typed word, albums with fewer
     * than half of them leave the row: "love poetry and revolution" finds the compilation, and
     * three unrelated albums sharing one of its words go. Kept anyway: the other albums by the
     * artist of an album with every word (not "Various Artists"), so "the weeknd blinding lights"
     * still shows After Hours, the album the song is on, beside the single.
     */
    internal fun trimAlbums(query: SearchRanking.Query, ranked: List<AlbumSummary>): List<AlbumSummary> {
        val complete = ranked.filter { albumMatch(query, it).complete }
        if (complete.isEmpty()) return ranked
        val theirArtists = complete.map { artistKey(it.artist) }.filter { it.isNotEmpty() && it !in VARIOUS_ARTISTS }.toSet()
        return ranked.filter { album ->
            val match = albumMatch(query, album)
            match.found * 2 >= match.wanted || artistKey(album.artist) in theirArtists
        }
    }

    /**
     * The Artists row's cut, like the Albums one: YouTube lists loosely related acts for a query
     * that is clearly a title ("love poetry and revolution" brought The Last Poets and Gil
     * Scott-Heron). An artist stays when
     *  - their name has at least half of the typed words ("simon and garfunkel" keeps Paul Simon), or
     *  - they are credited on a song or an album shown that has every typed word ("the weeknd
     *    blinding lights" keeps The Weeknd through the song; "creep" keeps Radiohead), or
     *  - they are YouTube's top card (which also forgives a misspelling: "radiohed").
     * None left, no Artists row.
     */
    internal fun trimArtists(
        query: SearchRanking.Query,
        ranked: List<ArtistSummary>,
        topArtistId: String?,
        answeringSongs: List<TrackSummary>,
        answeringAlbums: List<AlbumSummary>,
    ): List<ArtistSummary> {
        val credited = (
            answeringSongs.filter { songMatch(query, it).complete }.map { it.artist } +
                answeringAlbums.filter { albumMatch(query, it).complete }.map { it.artist }
            ).flatMap(::credits).map(::artistKey).filter { it.isNotEmpty() && it !in VARIOUS_ARTISTS }.toSet()
        return ranked.filter { artist ->
            val match = artistMatch(query, artist)
            match.found * 2 >= match.wanted || artist.id == topArtistId || artistKey(artist.name) in credited
        }
    }

    /**
     * Every act a credit names, and the credit whole: "Karsh Kale, Dub Sharma, Rishi Rich & DIVINE"
     * is each of the four; "Simon & Garfunkel" is also itself.
     */
    private fun credits(artist: String): List<String> =
        listOf(artist) + CREDIT_SEPARATOR.split(artist).map { it.trim() }.filter { it.isNotEmpty() }

    private val CREDIT_SEPARATOR = Regex("""\s*,\s*|\s+&\s+|\s+(?:and|x|with|feat\.?|ft\.?|featuring)\s+""", RegexOption.IGNORE_CASE)

    /**
     * The same release from two places: the [isSameAlbum] test the album page uses to find a
     * Qobuz album on YouTube Music (#481: title once editions and credits are set aside, artist,
     * year within one), a single never the same as an album of its name, and an edition with
     * more on it named on one side only is another album: Qobuz's "Kind Of Blue (Legacy
     * Edition)" (21 tracks) stays beside YouTube's "Kind of Blue" (5), where the album page
     * would take either for the other. A remaster or a year is the same album, and so are
     * "Deluxe" and "Deluxe Edition".
     */
    internal fun sameRelease(kept: AlbumSummary, other: AlbumSummary): Boolean {
        val keptKind = kindOf(kept)
        val otherKind = kindOf(other)
        if (keptKind != null && otherKind != null && keptKind != otherKind) return false
        val keptWords = SearchRanking.words(kept.title).toSet()
        val otherWords = SearchRanking.words(other.title).toSet()
        if (((keptWords - otherWords) + (otherWords - keptWords)).any { it in BIGGER_EDITION }) return false
        return isSameAlbum(kept, other.title, other.artist, other.year, qobuzTrackCount = other.trackCount)
    }

    /** Words naming an edition with more on it than the album: one side naming it is another album. */
    private val BIGGER_EDITION = setOf(
        "deluxe", "expanded", "legacy", "anniversary", "bonus", "super", "complete", "special",
        "collector", "collectors", "limited", "platinum",
    )

    /**
     * Two Qobuz albums that are one release: the same id, or the same title word for word (not
     * edition-blind like [sameRelease]: "Kind Of Blue (Legacy Edition)" is its own album here),
     * artist and year, and both singles or neither. Qobuz lists a release's hi-res and CD copies
     * as two albums titled alike.
     */
    internal fun sameQobuzRelease(kept: AlbumSummary, other: AlbumSummary): Boolean {
        if (kept.id == other.id) return true
        val keptKind = kindOf(kept)
        val otherKind = kindOf(other)
        return SearchRanking.words(kept.title) == SearchRanking.words(other.title) &&
            artistKey(kept.artist) == artistKey(other.artist) &&
            yearsAgree(kept.year, other.year) &&
            (keptKind == null || otherKind == null || keptKind == otherKind)
    }

    /** Single or not, where the card says: YouTube's label, or a Qobuz track count (1 to 3 is a single). */
    private fun kindOf(album: AlbumSummary): Boolean? {
        val label = album.releaseType?.lowercase()
        if (label != null) return label == "single"
        val count = album.trackCount ?: return null
        return count in 1..3
    }

    /**
     * Somebody's upload or a podcast episode by YouTube's own label (UGC, PODCAST_EPISODE). Also how
     * a top card is told apart: a music video (OMV) top card stays.
     */
    internal fun isUploadOrEpisode(track: TrackSummary): Boolean =
        track.musicVideoType == MusicVideoType.UGC.name || track.musicVideoType == MusicVideoType.PODCAST_EPISODE.name

    /** A row that only fills what is left after every other: an upload, an episode, or a video whose picture is one of its frames. */
    internal fun isLesserRow(track: TrackSummary): Boolean =
        isUploadOrEpisode(track) || ArtUrlUpgrader.isYouTubeVideoThumbnail(track.thumbnailUrl)

    private fun songMatch(query: SearchRanking.Query, t: TrackSummary) =
        SearchRanking.match(query, t.title, listOfNotNull(t.artist, t.album))

    private fun albumMatch(query: SearchRanking.Query, a: AlbumSummary) =
        SearchRanking.match(query, a.title, listOf(a.artist))

    private fun artistMatch(query: SearchRanking.Query, a: ArtistSummary) =
        SearchRanking.match(query, a.name)

    private fun artistKey(name: String) = SearchRanking.words(name).joinToString(" ")

    /** How the catalogs name a compilation's artist; never "the same artist" across albums. */
    private val VARIOUS_ARTISTS = setOf("various artists", "various", "verschiedene interpreten", "multi artistes", "va")
}
