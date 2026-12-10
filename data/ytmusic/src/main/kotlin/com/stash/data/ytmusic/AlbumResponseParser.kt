package com.stash.data.ytmusic

import com.stash.data.ytmusic.model.AlbumDetail
import com.stash.data.ytmusic.model.AlbumSummary
import com.stash.data.ytmusic.model.TrackSummary
import kotlinx.serialization.json.JsonObject

/**
 * Parser for the InnerTube `browse(albumBrowseId)` response.
 *
 * Production album responses use `twoColumnBrowseResultsRenderer`:
 *   - `secondaryContents.sectionListRenderer.contents[]` — tracklist
 *     (`musicShelfRenderer`) and the "More by this artist" carousel
 *     (`musicCarouselShelfRenderer`).
 *   - `tabs[0].tabRenderer.content.sectionListRenderer.contents[0]
 *     .musicResponsiveHeaderRenderer` — album title / artist /
 *     year / cover art.
 *
 * Missing shelves surface as empty lists rather than throwing so the UI can
 * render partial state when a region block or a shape-drift breaks the
 * tracklist parse.
 */
internal object AlbumResponseParser {

    fun parse(browseId: String, response: JsonObject): AlbumDetail {
        val twoColumn = response.navigatePath(
            "contents", "twoColumnBrowseResultsRenderer",
        )?.asObject()

        val header = twoColumn
            ?.navigatePath("tabs")?.firstArray()?.firstOrNull()?.asObject()
            ?.navigatePath(
                "tabRenderer", "content", "sectionListRenderer", "contents",
            )?.firstArray()?.firstOrNull()?.asObject()
            ?.get("musicResponsiveHeaderRenderer")?.asObject()

        val title = header?.navigatePath("title", "runs")?.firstArray()
            ?.firstOrNull()?.asObject()?.get("text")?.asString()
            ?: "Unknown album"

        val (artist, artistId) = parseArtistFromStrapline(header)
        val year = parseYearFromSubtitle(header)

        val thumbnails = header?.navigatePath(
            "thumbnail", "musicThumbnailRenderer", "thumbnail", "thumbnails",
        )?.asArray()
            ?: header?.navigatePath(
                "thumbnail", "croppedSquareThumbnailRenderer", "thumbnail", "thumbnails",
            )?.asArray()
        val thumbnailUrl = com.stash.core.common.ArtUrlUpgrader.upgrade(
            thumbnails?.maxByOrNull {
                it.asObject()?.get("width")?.asString()?.toIntOrNull() ?: 0
            }?.asObject()?.get("url")?.asString(),
        )

        var tracks = emptyList<TrackSummary>()
        var moreByArtist = emptyList<AlbumSummary>()

        val secondarySections = twoColumn?.navigatePath(
            "secondaryContents", "sectionListRenderer", "contents",
        )?.asArray().orEmpty()
        for (section in secondarySections) {
            val obj = section.asObject() ?: continue
            obj["musicShelfRenderer"]?.asObject()?.let { shelf ->
                if (tracks.isEmpty()) tracks = parseAlbumTracks(shelf, fallbackArtist = artist)
            }
            obj["musicCarouselShelfRenderer"]?.asObject()?.let { carousel ->
                if (moreByArtist.isEmpty()) moreByArtist = parseAlbumsCarousel(carousel)
            }
        }

        // Fallback for older single-column layout responses (defensive).
        if (tracks.isEmpty() && moreByArtist.isEmpty()) {
            val singleColumnSections = response.navigatePath(
                "contents", "singleColumnBrowseResultsRenderer", "tabs",
            )?.firstArray()?.firstOrNull()?.asObject()
                ?.navigatePath("tabRenderer", "content", "sectionListRenderer", "contents")
                ?.asArray().orEmpty()
            for (section in singleColumnSections) {
                val obj = section.asObject() ?: continue
                obj["musicShelfRenderer"]?.asObject()?.let { shelf ->
                    if (tracks.isEmpty()) tracks = parseAlbumTracks(shelf, fallbackArtist = artist)
                }
                obj["musicCarouselShelfRenderer"]?.asObject()?.let { carousel ->
                    if (moreByArtist.isEmpty()) moreByArtist = parseAlbumsCarousel(carousel)
                }
            }
        }

        return AlbumDetail(
            id = browseId,
            title = title,
            artist = artist,
            artistId = artistId,
            thumbnailUrl = thumbnailUrl,
            year = year,
            tracks = tracks,
            moreByArtist = moreByArtist,
        )
    }

    /**
     * The album's songs, each by its album recording: a row that plays the song's music
     * video takes the album song's id from its credits ([albumRowSongVideoId]), so the
     * album plays, saves and likes what search finds (#971). The row's video type
     * described the video and is dropped with it.
     */
    private fun parseAlbumTracks(shelf: JsonObject, fallbackArtist: String): List<TrackSummary> =
        shelf["contents"]?.asArray().orEmpty().mapNotNull { item ->
            val row = item.asObject()?.get("musicResponsiveListItemRenderer")?.asObject()
                ?: return@mapNotNull null
            val track = parseTrackSummaryFromListItem(row, fallbackArtist = fallbackArtist)
                ?: return@mapNotNull null
            albumRowSongVideoId(row)?.let { song -> track.copy(videoId = song, musicVideoType = null) } ?: track
        }

    /**
     * In `musicResponsiveHeaderRenderer`, the artist lives in
     * `straplineTextOne.runs[]`. Each run with a `browseEndpoint.browseId` that
     * starts with `UC…` or `MPLAUC…` is an artist link; when every name is one,
     * multiple collab artists are joined with ", " to match the search-top-card
     * convention.
     *
     * A name without a link is still the artist: a compilation's strapline is a
     * bare "Various Artists" run, and a soundtrack's can link some of its acts and
     * not others ("Karsh Kale" unlinked, then "Dub Sharma", "Rishi Rich" and
     * "DIVINE" linked; live 2026-12-10). Reading links only made the first
     * "Unknown artist" and dropped Karsh Kale from the second. When any name has no
     * link, the strapline is taken as written ("Karsh Kale, Dub Sharma, Rishi Rich
     * & DIVINE", as the search card shows it); the first linked act still gives
     * [AlbumDetail.artistId].
     */
    private fun parseArtistFromStrapline(header: JsonObject?): Pair<String, String?> {
        val runs = header?.navigatePath("straplineTextOne", "runs")?.asArray()
            ?: return AlbumDetail.UNKNOWN_ARTIST to null
        val names = mutableListOf<String>()
        val written = StringBuilder()
        var unlinkedName = false
        var id: String? = null
        for (run in runs) {
            val obj = run.asObject() ?: continue
            val text = obj["text"]?.asString() ?: continue
            written.append(text)
            val browseId = obj.navigatePath(
                "navigationEndpoint", "browseEndpoint", "browseId",
            )?.asString()
            if (browseId != null &&
                (browseId.startsWith("UC") || browseId.startsWith("MPLAUC"))
            ) {
                names.add(text)
                if (id == null) id = normalizeArtistBrowseId(browseId)
            } else if (!isCreditSeparator(text)) {
                unlinkedName = true
            }
        }
        val artist = when {
            unlinkedName -> written.toString().trim()
            names.isNotEmpty() -> names.joinToString(", ")
            else -> ""
        }.ifBlank { AlbumDetail.UNKNOWN_ARTIST }
        return artist to id
    }

    /** A run between two names (", ", " & ", " • ", " and ", " x "), not a name. */
    private fun isCreditSeparator(text: String): Boolean {
        val t = text.trim()
        return t.none { it.isLetterOrDigit() } || t.lowercase() in SEPARATOR_WORDS
    }

    private val SEPARATOR_WORDS = setOf("and", "x", "with", "feat.", "feat", "ft.", "ft", "featuring")

    /**
     * In `musicResponsiveHeaderRenderer`, year lives in `subtitle.runs[]` — a
     * run whose text matches [YEAR_REGEX]. Typical shape: "Album • 2005".
     */
    private fun parseYearFromSubtitle(header: JsonObject?): String? {
        val runs = header?.navigatePath("subtitle", "runs")?.asArray() ?: return null
        return runs.mapNotNull { it.asObject()?.get("text")?.asString() }
            .firstOrNull { it.matches(YEAR_REGEX) }
    }
}
