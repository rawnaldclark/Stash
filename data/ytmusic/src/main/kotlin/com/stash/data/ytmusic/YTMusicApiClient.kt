package com.stash.data.ytmusic

import android.util.Log
import com.stash.core.common.TrackCanonical
import com.stash.core.common.extensions.toCanonical
import com.stash.core.common.splitArtistCredits
import com.stash.core.model.SyncResult
import com.stash.data.ytmusic.model.AlbumDetail
import com.stash.data.ytmusic.model.AlbumSearch
import com.stash.data.ytmusic.model.AlbumSource
import com.stash.data.ytmusic.model.AlbumSummary
import com.stash.data.ytmusic.model.ArtistLookup
import com.stash.data.ytmusic.model.ArtistPhotoResolution
import com.stash.data.ytmusic.model.ArtistProfile
import com.stash.data.ytmusic.model.PagedAlbums
import com.stash.data.ytmusic.model.ArtistSummary
import com.stash.data.ytmusic.model.MoodGrids
import com.stash.data.ytmusic.model.MoodPage
import com.stash.data.ytmusic.model.MusicVideoType
import com.stash.data.ytmusic.model.PagedPlaylists
import com.stash.data.ytmusic.model.PagedTracks
import com.stash.data.ytmusic.model.SearchAllResults
import com.stash.data.ytmusic.model.SearchResultSection
import com.stash.data.ytmusic.model.TrackSummary
import com.stash.data.ytmusic.model.YTMusicPlaylist
import com.stash.data.ytmusic.model.YTMusicTrack
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * High-level YouTube Music client that wraps [InnerTubeClient] and parses the
 * deeply-nested InnerTube renderer responses into simple DTOs.
 *
 * InnerTube responses consist of nested "renderer" objects (e.g.
 * `musicShelfRenderer`, `musicResponsiveListItemRenderer`) whose structure
 * varies between endpoints and can change without notice. This parser uses
 * best-effort extraction with lenient fallback defaults so that partial
 * responses still yield usable data.
 */
@Singleton
class YTMusicApiClient @Inject constructor(
    private val innerTubeClient: InnerTubeClient,
) {
    /** Whether YouTube refuses searches just now ([YouTubeSearchGate]): a caller with many to make stops, one in a hurry doesn't ask. */
    val searchRefused: Boolean get() = innerTubeClient.searchGate.refuses

    companion object {
        private const val TAG = "StashYTApi"

        /** InnerTube browse ID for the YouTube Music home feed. */
        private const val BROWSE_HOME = "FEmusic_home"

        /** Home-feed pages read per sync: page one plus up to four continuations. */
        private const val HOME_MAX_PAGES = 5

        /**
         * Library Playlists tab — user-created + user-saved playlists.
         * Returns a tabbed browse with a `gridRenderer` of
         * `musicTwoRowItemRenderer` items. Each item's
         * `navigationEndpoint.browseEndpoint.browseId` resolves to the
         * same `VL{playlistId}` format as every other playlist in the
         * system, so [getPlaylistTracks] works without modification.
         */
        private const val BROWSE_LIBRARY_PLAYLISTS = "FEmusic_liked_playlists"

        private const val HTTP_UNAUTHORIZED = 401

        /**
         * Library Albums tab — albums the user saved (heart/"Add to library"
         * on an album page). Same `gridRenderer` shape as
         * [BROWSE_LIBRARY_PLAYLISTS], but each tile's browseId is an
         * `MPREb_…` album id rather than a `VL…` playlist id, so it must be
         * fetched via [getAlbum], not [getPlaylistTracks].
         */
        private const val BROWSE_LIBRARY_ALBUMS = "FEmusic_liked_albums"

        /** Safety cap on continuation depth. ~10K items @ 100/page. */
        internal const val MAX_PAGES = 100

        /**
         * Cap for radio playlists (browseId VLRD*, raw RD*). YT Music radios
         * emit a continuation token after every page — walking them is
         * effectively infinite. The initial page (~100 tracks) already
         * exceeds the user's expectation for these "Daily Mix"-style surfaces.
         */
        internal const val RADIO_MAX_PAGES = 1

        /** Pages of a playlist the album page reads ([getPlaylistAlbum]): about 300 songs, more than a mood's playlists hold. */
        internal const val PLAYLIST_PAGE_MAX_PAGES = 3

        /** YouTube Music's Moods & genres page: the "Moods & moments" and "Genres" grids ([getMoodGrids]). */
        private const val BROWSE_MOODS_AND_GENRES = "FEmusic_moods_and_genres"

        /** Backoff delays (ms) between retries on transient failures. */
        private val RETRY_BACKOFFS_MS = listOf(500L, 1500L)

        /**
         * ytmusicapi-derived filter selector constraining search to the "Artists"
         * shelf. Forces the clean `musicShelfRenderer` shape (vs. the flat
         * `itemSectionRenderer` variant ambiguous queries otherwise return, where
         * no artist shelf parses). Verified live: top row = Official Artist Channel.
         */
        private const val ARTISTS_FILTER = "EgWKAQIgAWoKEAkQChAFEAMQBA%3D%3D"

        /**
         * Whether a home-feed playlist ID is an algorithmic mix worth syncing.
         *
         * Explicit-reject-first, then accept broad personalized radios. YouTube
         * mix IDs are recognizable by prefix because they are generated, not
         * user-created:
         * - Accept `RD*` / `VLRD*` — personalized radios (Daily/Discover/Supermix,
         *   `RDMM` My Mix, `RDAT*` artist/track radios, `RDEM*` "em" mixes, …).
         *   Known ceiling: `RDAM*` album radios also ride the `RD*` accept
         *   (pinned by YTMixFilterTest.keepsAlbumRadio; add a deny-set only if
         *   B4 device-verify shows junk album radios).
         * - Accept `LM` — Liked Music.
         *
         * Explicitly rejects (these never start with `RD`, and the reject runs
         * first regardless):
         * - `MPRE*` — album browse IDs
         * - `UC*` — channel IDs (artists)
         * - `VLPL*` / `PL*` — user-created playlists (community content)
         * - `OLAK5uy_*` — album content playlists
         *
         * Pure (only inspects the string) so [YTMixFilterTest] calls it directly.
         */
        internal fun isAllowedMixPlaylist(playlistId: String): Boolean {
            // Explicit rejects first (albums, user playlists, channels, album
            // content). None of these start with "RD", so the accept below is
            // safe, but reject-first makes the intent unambiguous.
            if (playlistId.startsWith("MPRE") ||
                playlistId.startsWith("UC") ||
                playlistId.startsWith("VLPL") || playlistId.startsWith("PL") ||
                playlistId.startsWith("OLAK5uy_")
            ) {
                return false
            }
            // Personalized mixes/radios + built-ins.
            return playlistId.startsWith("RD") || playlistId.startsWith("VLRD") ||
                playlistId == "RDMM" ||
                playlistId == "LM"
        }
    }

    /**
     * Fetches the authenticated user's YT Music Liked Songs — the playlist
     * surface marked with the red heart icon in the YT Music Library.
     *
     * Identified by the special playlist ID `LM` (browseId `VLLM`), this is
     * the same playlist endpoint as any other user playlist — it just has a
     * fixed ID. ytmusicapi's `get_liked_songs()` resolves to `get_playlist("LM")`
     * for the same reason.
     *
     * Note: this is **distinct** from `FEmusic_liked_videos`, which is YouTube
     * proper's "Liked Videos" feature (mostly non-music thumb-ups). Earlier
     * versions of this method incorrectly used that endpoint and capped at
     * the user's much smaller liked-videos count rather than their actual
     * Liked Songs library.
     */
    suspend fun getLikedSongs(): SyncResult<PagedTracks> = getPlaylistTracks("LM")

    /**
     * Fetches mix playlists from the YouTube Music home feed.
     *
     * The home feed contains personalized playlists (mixes, radio stations,
     * etc.) rendered as carousels. This method extracts playlist items from
     * `musicCarouselShelfRenderer` sections whose titles suggest they are mixes.
     *
     * @return List of [YTMusicPlaylist] representing discovered mixes.
     */
    suspend fun getHomeMixes(): SyncResult<List<YTMusicPlaylist>> {
        val response = innerTubeClient.browse(BROWSE_HOME)
        if (response == null) {
            return SyncResult.Error("InnerTube browse($BROWSE_HOME) returned null — check CLIENT_VERSION or cookie")
        }
        // The first page holds only a few shelves; "Mixed for you" (My Supermix, My Mix N,
        // New Release Mix) often sits further down, and reading page one alone found 5 mixes
        // on a real account (2026-10-29). Follow the feed's own continuations, a few pages deep.
        val found = parseMixesFromHome(response).toMutableList()
        var token = homeContinuationToken(response)
        var pages = 1
        while (token != null && pages < HOME_MAX_PAGES) {
            val next = innerTubeClient.browseContinuation(token) ?: break
            pages++
            found += parseMixesFromHome(next)
            token = homeContinuationToken(next)
        }
        val mixes = found.distinctBy { it.playlistId }
        Log.d(TAG, "getHomeMixes: ${mixes.size} mixes over $pages page(s)")
        return if (mixes.isEmpty()) {
            SyncResult.Empty("Home feed returned no mixes")
        } else {
            SyncResult.Success(mixes)
        }
    }

    /**
     * Whether the stored sign-in no longer works, asked of the page a sync reads the account's playlists from.
     *
     * YouTube answers a dead sign-in as it would a visitor: no error, an empty library. Every sync then "worked"
     * and found nothing new, for weeks (ParaliyzedEvo/Stash#481). Its own mark on the answer ([signedInMark]) is
     * what tells that from an account with no playlists. A dead sign-in with a Brand Account profile picked (#664)
     * is refused instead (401).
     *
     * True only when YouTube says so: refused, or marked signed out with no playlist on the page. No answer, any
     * other refusal or an answer without the mark is false: a wrong "expired" would stop the sync of a library that
     * is fine.
     */
    suspend fun isSignInExpired(): Boolean {
        val outcome = innerTubeClient.browseOutcome(BROWSE_LIBRARY_PLAYLISTS)
        if (outcome.statusCode == HTTP_UNAUTHORIZED) return true
        val page = outcome.body ?: return false
        return signedInMark(page) == false && parseUserPlaylists(page).isEmpty()
    }

    /**
     * Fetches the authenticated user's Library → Playlists tab — every
     * playlist they created or saved, regardless of whether it came from
     * Home mixes or an external share. Built-in pseudo-playlists (Liked
     * Music / Episodes for Later) are filtered out so they don't create
     * duplicate sync rows alongside [getLikedSongs].
     *
     * Requires a valid SAPISID cookie; an unauthenticated browse returns
     * an empty library.
     */
    suspend fun getUserPlaylists(): SyncResult<PagedPlaylists> {
        val response = innerTubeClient.browse(BROWSE_LIBRARY_PLAYLISTS)
            ?: return SyncResult.Error("InnerTube browse($BROWSE_LIBRARY_PLAYLISTS) returned null")

        val paginated = paginateBrowse(response) { page ->
            val isContinuation = page["continuationContents"] != null || page["onResponseReceivedActions"] != null
            if (isContinuation) parseUserPlaylistsContinuationPage(page) else parseUserPlaylists(page)
        }

        // distinctBy: grid continuations can repeat items across page boundaries
        // (see getSavedAlbums) — the per-page parsers only dedupe within a
        // single page via their own seenIds set.
        val playlists = paginated.items.distinctBy { it.playlistId }

        if (playlists.isEmpty()) {
            return SyncResult.Empty("Library returned no playlists")
        }
        return SyncResult.Success(
            PagedPlaylists(
                playlists = playlists,
                partial = paginated.partial,
                partialReason = paginated.partialReason,
            )
        )
    }

    /**
     * Fetches the authenticated user's Library → Albums tab — every album
     * they saved. Each entry is a summary only (title/artist/cover); the
     * caller must follow up with [getAlbum] per album to get its tracklist,
     * since album browseIds don't resolve through [getPlaylistTracks].
     *
     * Requires a valid SAPISID cookie; an unauthenticated browse returns
     * an empty library.
     */
    suspend fun getSavedAlbums(): SyncResult<PagedAlbums> {
        val response = innerTubeClient.browse(BROWSE_LIBRARY_ALBUMS)
            ?: return SyncResult.Error("InnerTube browse($BROWSE_LIBRARY_ALBUMS) returned null")

        val paginated = paginateBrowse(response) { page ->
            val isContinuation = page["continuationContents"] != null || page["onResponseReceivedActions"] != null
            if (isContinuation) parseSavedAlbumsContinuationPage(page) else parseSavedAlbums(page)
        }

        // Grid pagination is now walked by extractContinuationToken (shape 5),
        // so paginated.partial is the honest signal — same as every other fetch
        // path. The old gridHasUnhandledContinuation probe MUST NOT come back:
        // page 1 of a multi-page grid always carries a trailing
        // continuationItemRenderer, so it would now report partial forever, and
        // a permanently-partial snapshot makes DiffWorker.snapshotUnreliable()
        // skip the snapshot_id/trackCount stamp on every run.
        //
        // distinctBy: YT grids repeat items across continuation boundaries, and
        // parseSavedAlbums only dedupes within a single page.
        val albums = paginated.items.distinctBy { it.id }

        if (albums.isEmpty()) {
            return SyncResult.Empty("Library returned no albums")
        }
        return SyncResult.Success(
            PagedAlbums(
                albums = albums,
                partial = paginated.partial,
                partialReason = paginated.partialReason,
            )
        )
    }

    /**
     * Extracts saved albums from the `FEmusic_liked_albums` browse response.
     * Mirrors [parseUserPlaylists]'s dual-shape walk (grid vs. shelf); the
     * only structural difference is the tile's browseId prefix (`MPREb_`
     * instead of `VL`) and its subtitle content (artist/year, not track count).
     */
    private fun parseSavedAlbums(response: JsonObject): List<AlbumSummary> {
        val albums = mutableListOf<AlbumSummary>()
        val seenIds = mutableSetOf<String>()

        val tabs = response.navigatePath(
            "contents", "singleColumnBrowseResultsRenderer", "tabs",
        )?.asArray() ?: return emptyList()

        for (tab in tabs) {
            val sections = tab.asObject()
                ?.navigatePath("tabRenderer", "content", "sectionListRenderer", "contents")
                ?.asArray()
                ?: continue

            for (section in sections) {
                val sectionObj = section.asObject() ?: continue

                val gridItems = sectionObj
                    .get("gridRenderer")?.asObject()
                    ?.get("items")?.asArray()
                val itemSectionGridItems = sectionObj
                    .get("itemSectionRenderer")?.asObject()
                    ?.get("contents")?.asArray()
                    ?.firstOrNull()?.asObject()
                    ?.get("gridRenderer")?.asObject()
                    ?.get("items")?.asArray()

                val items = gridItems ?: itemSectionGridItems ?: continue

                for (item in items) {
                    val renderer = item.asObject()
                        ?.get("musicTwoRowItemRenderer")?.asObject()
                        ?: continue

                    val album = parseSingleAlbumFromTwoRowRenderer(renderer) ?: continue
                    if (!seenIds.add(album.id)) continue
                    albums.add(album)
                }
            }
        }

        Log.d(TAG, "parseSavedAlbums: found ${albums.size} library albums")
        return albums
    }

    /**
     * Continuation-shape parser for the saved-albums grid. UNVERIFIED against
     * a live paginated response — modeled on ytmusicapi's `gridContinuation`
     * shape, the album-grid analogue of [parseUserPlaylistsContinuationPage]'s
     * `musicShelfContinuation`. If a user's library is large enough to
     * paginate and albums stop appearing past the first page, check this
     * path first — [extractContinuationToken] may need a matching
     * `gridContinuation` case added alongside its existing shapes.
     */
    private fun parseSavedAlbumsContinuationPage(response: JsonObject): List<AlbumSummary> {
        val out = mutableListOf<AlbumSummary>()

        fun collect(items: JsonArray?) {
            for (item in items ?: return) {
                val renderer = item.asObject()
                    ?.get("musicTwoRowItemRenderer")?.asObject()
                    ?: continue  // skips the trailing continuationItemRenderer
                parseSingleAlbumFromTwoRowRenderer(renderer)?.let { out.add(it) }
            }
        }

        // Legacy envelope.
        collect(
            response.navigatePath("continuationContents", "gridContinuation", "items")?.asArray()
        )
        // Current envelope — grid continuations now arrive as append actions,
        // the same shape the twoColumn playlist path already handles. Without
        // this branch the page parses to zero albums and pagination looks like
        // it succeeded while dropping everything past page 1.
        response["onResponseReceivedActions"]?.asArray()?.forEach { action ->
            collect(
                action.asObject()
                    ?.navigatePath("appendContinuationItemsAction", "continuationItems")
                    ?.asArray()
            )
        }
        return out
    }

    /**
     * Parses one album tile from a `musicTwoRowItemRenderer`. Rejects
     * anything whose browseId isn't album-shaped (`MPREb_`) — the Library
     * Albums grid is expected to be album-only, but this guards against an
     * unexpected tile type (e.g. a "Browse more" card) the same way
     * [parseSinglePlaylistFromTwoRowRenderer] guards on `VL`.
     *
     * The subtitle for an album tile is typically "Album • <Artist> • <Year>"
     * (no fixed run count observed live) — extracted defensively by
     * excluding known type words and a bare 4-digit year rather than by
     * fixed run index.
     */
    private fun parseSingleAlbumFromTwoRowRenderer(renderer: JsonObject): AlbumSummary? {
        val browseId = renderer.navigatePath(
            "navigationEndpoint", "browseEndpoint", "browseId",
        )?.asString() ?: return null
        if (!browseId.startsWith("MPREb")) return null

        val title = renderer["title"]?.asObject()
            ?.get("runs")?.asArray()
            ?.firstOrNull()?.asObject()
            ?.get("text")?.asString()
            ?: return null

        val thumbnailUrl = renderer.navigatePath(
            "thumbnailRenderer", "musicThumbnailRenderer",
            "thumbnail", "thumbnails",
        )?.firstArray()?.lastOrNull()
            ?.asObject()?.get("url")?.asString()
            ?.let { com.stash.core.common.ArtUrlUpgrader.upgrade(it) }

        val subtitleRuns = renderer["subtitle"]?.asObject()
            ?.get("runs")?.asArray()
            ?.mapNotNull { it.asObject()?.get("text")?.asString() }
            ?: emptyList()
        val yearRegex = Regex("""^\d{4}$""")
        val year = subtitleRuns.firstOrNull { it.matches(yearRegex) }
        val artist = subtitleRuns.firstOrNull { run ->
            run.isNotBlank() &&
                run != "Album" && run != "EP" && run != "Single" &&
                run.trim() != "•" &&
                !run.matches(yearRegex)
        } ?: ""

        return AlbumSummary(
            id = browseId,
            title = title,
            artist = artist,
            thumbnailUrl = thumbnailUrl,
            year = year,
            source = AlbumSource.YOUTUBE,
        )
    }

    /**
     * Fetches all tracks in a specific YouTube Music playlist, walking all
     * continuation pages and returning a [PagedTracks] result.
     *
     * The browse ID for playlists is `VL` + the playlist ID (e.g. `VLPLxxxxxx`).
     * If the playlist header contains a track count, [PagedTracks.expectedCount] is
     * populated and a 95%-threshold check is applied — if fewer than 95% of the
     * expected tracks were fetched, [PagedTracks.partial] is set to true.
     *
     * @param playlistId The playlist ID (without the `VL` prefix).
     * @return [SyncResult.Success] wrapping [PagedTracks], [SyncResult.Empty]
     *   if no tracks were found, or [SyncResult.Error] on a null initial response.
     */
    suspend fun getPlaylistTracks(
        playlistId: String,
        maxPages: Int = MAX_PAGES,
    ): SyncResult<PagedTracks> {
        val browseId = if (playlistId.startsWith("VL")) playlistId else "VL$playlistId"
        // Radio IDs (RD*, including VLRD*) are infinite continuation chains.
        // Auto-cap at 1 page regardless of caller — getUserPlaylists() can also
        // return radios that the user has saved to their library, and we must
        // not walk those greedily. Caller-supplied lower caps still win.
        val isRadio = browseId.startsWith("VLRD") || browseId.startsWith("RD")
        val effectiveMaxPages = if (isRadio) minOf(maxPages, RADIO_MAX_PAGES) else maxPages
        if (isRadio && effectiveMaxPages < maxPages) {
            Log.d(TAG, "getPlaylistTracks: $browseId is radio, capping to $effectiveMaxPages page(s)")
        }
        val response = innerTubeClient.browse(browseId)
            ?: return SyncResult.Error("InnerTube browse($browseId) returned null")
        Log.d(TAG, "getPlaylistTracks: response top-level keys: ${response.keys}")

        val expectedCount = extractExpectedTrackCount(response)
        val paginated = paginateBrowse(response, maxPages = effectiveMaxPages) { page ->
            val isContinuation = page["continuationContents"] != null || page["onResponseReceivedActions"] != null
            if (isContinuation) parseContinuationPage(page) else parseTracksFromBrowse(page)
        }

        if (paginated.items.isEmpty()) {
            return SyncResult.Empty("Playlist $playlistId returned no tracks")
        }

        val (partial, partialReason) = verifyExpectedCount(
            fetched = paginated.items.size,
            expected = expectedCount,
            existingPartial = paginated.partial,
            existingReason = paginated.partialReason,
        )

        return SyncResult.Success(
            PagedTracks(
                tracks = paginated.items,
                expectedCount = expectedCount,
                partial = partial,
                partialReason = partialReason,
            )
        )
    }

    /**
     * Extends [paginateBrowse]'s partial signal with the count-vs-header check.
     * If fetched count is below 95% of expected, mark partial (and append the
     * count info to the existing reason if there already was one).
     */
    private fun verifyExpectedCount(
        fetched: Int,
        expected: Int?,
        existingPartial: Boolean,
        existingReason: String?,
    ): Pair<Boolean, String?> {
        if (expected == null) return existingPartial to existingReason
        if (fetched >= expected * 0.95) return existingPartial to existingReason

        val countReason = "fetched $fetched of $expected expected"
        Log.w(TAG, "verifyExpectedCount: $countReason")
        val combined = if (existingReason == null) countReason else "$existingReason; $countReason"
        return true to combined
    }

    /**
     * Sectioned Search tab results.
     *
     * Wraps [InnerTubeClient.searchWithStatus]. InnerTube search returns shelves under
     * `contents.tabbedSearchResultsRenderer.tabs[0].tabRenderer.content.sectionListRenderer.contents`.
     * Each shelf is either a [musicCardShelfRenderer] (the tall "Top result"
     * card, at most one) or a named [musicShelfRenderer] (Songs / Artists /
     * Albums / Videos / Playlists / Community playlists / Featured playlists …).
     *
     * This method emits four section kinds in fixed order —
     * Top → Songs → Artists → Albums — skipping any shelf that is missing or
     * empty. The Songs list is capped at 4 rows per the Search tab spec.
     *
     * A missing `sectionListRenderer` or a zero-shelf response (e.g.
     * InnerTube's "No results" message) yields [SearchAllResults] with an
     * empty sections list — callers should render the empty-state UI in that
     * case. No answer at all (no connection, timeout, 429, 5xx) throws
     * [SearchUnavailableException] instead: it used to read as an empty
     * answer too, so an offline search showed "No results" and no Retry.
     *
     * @param query The search query string as typed by the user.
     * @return An ordered list of sections; empty if nothing matched.
     * @throws SearchUnavailableException when YouTube Music didn't answer.
     */
    /**
     * Resolve a single best YouTube **videoId** for [artist]/[title] via the
     * songs-FILTERED canonical matcher (the same path the download flow trusts).
     * Title-agnostic and prefers Topic/official audio (ATV/OMV). Far more robust
     * than [searchAll] for streaming fallback — `searchAll` gates on a literal
     * "Songs" shelf title and returns nothing for tracks YouTube labels
     * differently (older / compilation catalog), which silently broke playback.
     *
     * [explicit] is the source track's parental advisory: between the explicit
     * and clean copies of the song it picks the explicit one unless it is `false`
     * ([InnerTubeClient.searchCanonicalLookup]).
     */
    suspend fun searchCanonicalVideoId(artist: String, title: String, explicit: Boolean? = null): String? =
        innerTubeClient.searchCanonical(artist, title, explicit)

    /** [searchCanonicalVideoId] plus the matched song's square album art. */
    suspend fun searchCanonicalMatch(artist: String, title: String): CanonicalMatch? =
        innerTubeClient.searchCanonicalMatch(artist, title)

    suspend fun searchAll(query: String): SearchAllResults {
        val outcome = innerTubeClient.searchWithStatus(query)
        val response = outcome.body ?: throw SearchUnavailableException(outcome.statusCode)
        return parseSearchAll(response)
            .also { Log.d(TAG, "searchAll('$query'): ${it.sections.size} sections") }
    }

    /**
     * The Search tab's Songs: the songs-filtered search ([InnerTubeClient.SONGS_FILTER_PARAMS], the
     * one the matcher trusts), every row in YouTube's order. Signed out, an unfiltered search answers
     * in its flat layout, where any row with a video id reads as a song (uploads, podcast episodes)
     * and no row carries its album or length; the filtered search keeps its titled "Songs" shelf,
     * whose rows are catalogue songs with both. A flat answer is still read, in case YouTube serves one.
     *
     * @throws SearchUnavailableException when YouTube Music didn't answer.
     */
    suspend fun searchSongs(query: String): List<TrackSummary> {
        val outcome = innerTubeClient.searchWithStatus(query, InnerTubeClient.SONGS_FILTER_PARAMS)
        val response = outcome.body ?: throw SearchUnavailableException(outcome.statusCode)
        return parseSongsSearch(response)
            .also { Log.d(TAG, "searchSongs('$query'): ${it.size} songs") }
    }

    /** The songs of a songs-filtered search [response] ([searchSongs]). */
    private fun parseSongsSearch(response: JsonObject): List<TrackSummary> {
        val shelves = response.navigatePath(
            "contents", "tabbedSearchResultsRenderer", "tabs",
        )?.firstArray()?.firstOrNull()?.asObject()
            ?.navigatePath("tabRenderer", "content", "sectionListRenderer", "contents")
            ?.asArray()
            ?: return emptyList()
        val shelved = shelves.flatMap { shelf ->
            val renderer = shelf.asObject()?.get("musicShelfRenderer")?.asObject() ?: return@flatMap emptyList()
            val title = renderer.navigatePath("title", "runs")?.firstArray()
                ?.firstOrNull()?.asObject()?.get("text")?.asString()
            // A filtered answer's one shelf; an untitled one is read as the matcher reads it.
            if (title == null || title == "Songs") parseSongsShelf(renderer) else emptyList()
        }
        if (shelved.isNotEmpty()) return shelved
        return parseFlatSearchSections(shelves)
            .filterIsInstance<SearchResultSection.Songs>()
            .flatMap { it.tracks }
    }

    /**
     * The Search tab's extra Albums: the albums-filtered search ([InnerTubeClient.ALBUMS_FILTER_PARAMS]),
     * every row in YouTube's order. The unfiltered search lists only a few albums, and leaves out
     * some that match the words exactly (a various-artists box set); the filtered one lists them.
     * Its rows are list items, read like the flat search's album rows ([parseAlbumFromListItem]); a
     * shelf of cards is read like the unfiltered Albums shelf, and a flat answer is still read.
     *
     * @throws SearchUnavailableException when YouTube Music didn't answer.
     */
    suspend fun searchAlbums(query: String): List<AlbumSummary> {
        val outcome = innerTubeClient.searchWithStatus(query, InnerTubeClient.ALBUMS_FILTER_PARAMS)
        val response = outcome.body ?: throw SearchUnavailableException(outcome.statusCode)
        return parseAlbumsSearch(response)
            .also { Log.d(TAG, "searchAlbums('$query'): ${it.size} albums") }
    }

    /** The albums of an albums-filtered search [response] ([searchAlbums]). */
    private fun parseAlbumsSearch(response: JsonObject): List<AlbumSummary> {
        val shelves = response.navigatePath(
            "contents", "tabbedSearchResultsRenderer", "tabs",
        )?.firstArray()?.firstOrNull()?.asObject()
            ?.navigatePath("tabRenderer", "content", "sectionListRenderer", "contents")
            ?.asArray()
            ?: return emptyList()
        val shelved = shelves.flatMap { shelf ->
            val renderer = shelf.asObject()?.get("musicShelfRenderer")?.asObject() ?: return@flatMap emptyList()
            renderer["contents"]?.asArray().orEmpty().mapNotNull { item ->
                val row = item.asObject() ?: return@mapNotNull null
                row["musicResponsiveListItemRenderer"]?.asObject()?.let(::parseAlbumFromListItem)
                    ?: row["musicTwoRowItemRenderer"]?.asObject()?.let(::parseAlbumShelfCard)
            }
        }
        if (shelved.isNotEmpty()) return shelved
        return parseFlatSearchSections(shelves)
            .filterIsInstance<SearchResultSection.Albums>()
            .flatMap { it.albums }
    }

    /** Reads a search response into Search's sections, plus [SearchAllResults.topAlbum]. */
    private fun parseSearchAll(response: JsonObject): SearchAllResults {
        val shelves = response.navigatePath(
            "contents", "tabbedSearchResultsRenderer", "tabs",
        )?.firstArray()?.firstOrNull()?.asObject()
            ?.navigatePath("tabRenderer", "content", "sectionListRenderer", "contents")
            ?.asArray()
            ?: return SearchAllResults(emptyList())

        val sections = mutableListOf<SearchResultSection>()

        // 1. Top result — musicCardShelfRenderer appears at most once, usually first.
        val topCard = shelves.asSequence()
            .mapNotNull { it.asObject() }
            .firstOrNull { it.containsKey("musicCardShelfRenderer") }
            ?.get("musicCardShelfRenderer")?.asObject()
        topCard?.let { parseTopResultCard(it) }
            ?.let { sections.add(SearchResultSection.Top(it)) }

        // 2..4. Named musicShelfRenderer shelves, dispatched by their title text.
        for (shelf in shelves) {
            val renderer = shelf.asObject()?.get("musicShelfRenderer")?.asObject() ?: continue
            val title = renderer.navigatePath("title", "runs")?.firstArray()
                ?.firstOrNull()?.asObject()?.get("text")?.asString() ?: continue
            // Parsers live in SearchResponseParser.kt as top-level internal funcs.
            when (title) {
                "Songs" -> parseSongsShelf(renderer).takeIf { it.isNotEmpty() }
                    ?.let { sections.add(SearchResultSection.Songs(it.take(4))) }
                "Artists" -> parseArtistsShelf(renderer).takeIf { it.isNotEmpty() }
                    ?.let { sections.add(SearchResultSection.Artists(it)) }
                "Albums" -> parseAlbumsShelf(renderer).takeIf { it.isNotEmpty() }
                    ?.let { sections.add(SearchResultSection.Albums(it)) }
            }
        }

        // The titled musicShelfRenderer shape above is only served to
        // authenticated YT-Music clients in supported regions. Unauthenticated
        // / region-limited requests get a FLAT itemSectionRenderer list with no
        // titled shelves, which the loop above skips entirely — the user then
        // sees "No results found" over a response full of hits (issue #268).
        // Recover those rows when no list shelf matched.
        val hasListSections = sections.any {
            it is SearchResultSection.Songs ||
                it is SearchResultSection.Artists ||
                it is SearchResultSection.Albums
        }
        if (!hasListSections) {
            sections.addAll(parseFlatSearchSections(shelves))
        }

        return SearchAllResults(sections, topAlbum = topCard?.let { parseAlbumTopCard(it) })
    }

    /**
     * The albums a plain "<album> <artist>" search turns up, for a caller that
     * judges each candidate itself: the album screen's YouTube Music fallback for
     * albums Qobuz doesn't sell in the user's country (#481). Candidates are
     * YouTube's top-result card when it is an album ([SearchAllResults.topAlbum],
     * for a new release often the only place the search names the album), then the
     * Albums shelf. Unlike [resolveAlbum] it tells "YouTube answered and named no
     * such album" ([AlbumSearch.Answered] with no candidates) apart from "YouTube
     * didn't answer" ([AlbumSearch.Failed]: no connection, timeout, 429, 5xx), which
     * is worth a retry. A cancellation propagates.
     */
    suspend fun searchAlbums(album: String, artist: String): AlbumSearch {
        if (album.isBlank()) return AlbumSearch.Answered(topAlbum = null, shelf = emptyList())
        val query = if (artist.isBlank()) album else "$album $artist"
        val response = innerTubeClient.searchWithStatus(query).body
        if (response == null) {
            Log.w(TAG, "searchAlbums: no answer for '$query'")
            return AlbumSearch.Failed
        }
        val results = try {
            parseSearchAll(response)
        } catch (e: Exception) {
            Log.w(TAG, "searchAlbums: unreadable answer for '$query'", e)
            return AlbumSearch.Answered(topAlbum = null, shelf = emptyList())
        }
        return AlbumSearch.Answered(
            topAlbum = results.topAlbum,
            shelf = results.sections
                .filterIsInstance<SearchResultSection.Albums>()
                .firstOrNull()
                ?.albums
                .orEmpty(),
        )
    }

    /**
     * Resolve an album to its YouTube Music browse identity via a plain
     * search ([searchAlbums]). Unlike [resolveArtist] this has no dedicated filter
     * param — an ALBUMS_FILTER-equivalent isn't wired up — so this runs an
     * unfiltered search and picks the best album match:
     *
     *  1. YouTube's top-result card when it is an album by [artist] — for a new
     *     release often the only place the search names the album (#481). A card
     *     naming no artist doesn't count (a blank name "contains" every artist), and
     *     a card that is a Single gives way to an album of the same title on the shelf.
     *  2. Otherwise prefer an Albums-shelf result whose artist field matches
     *     [artist] (case-insensitive contains, either direction) — guards against
     *     a same-named album by a different artist ranking first.
     *  3. Otherwise take the first Albums-shelf result.
     *  4. When what 1 to 3 picked names another version than [album] does ("Blinding
     *     Lights (Instrumental)" for "Blinding Lights"), the release titled as asked,
     *     by [artist], is opened instead: from the same answer, else from the
     *     albums-filtered search, which lists more. With neither, the pick stands, and the
     *     caller that knows the song asks it first (`MusicPageFinder` in core:data).
     *
     * Used by the Now Playing / Library "View Album" actions, which open
     * the real remote album page — distinct from the local Albums library
     * tab, which just filters downloaded tracks.
     *
     * Returns null when [album] is blank, the search names no album, or on
     * failure. A cancellation propagates.
     */
    suspend fun resolveAlbum(album: String, artist: String): AlbumSummary? {
        val found = searchAlbums(album, artist) as? AlbumSearch.Answered ?: return null
        val picked = pickAlbum(found, artist) ?: return null
        if (TrackCanonical.version(picked.title).words == TrackCanonical.version(album).words) return picked
        return releaseTitled(album, artist, found.albums)
            ?: releaseTitled(album, artist, filteredAlbums("$album $artist"))
            ?: picked
    }

    /** The release by [artist] whose title names [album] in the same version, an album before a single; null when none does. */
    private fun releaseTitled(album: String, artist: String, albums: List<AlbumSummary>): AlbumSummary? =
        albums.filter { it.artist.isNotBlank() && artistsOverlap(it.artist, artist) && TrackCanonical.sameVersion(it.title, album) }
            .minByOrNull { if (it.releaseType.equals("Single", ignoreCase = true)) 1 else 0 }

    /** [searchAlbums] by words alone, or nothing when YouTube Music didn't answer it. */
    private suspend fun filteredAlbums(query: String): List<AlbumSummary> = try {
        searchAlbums(query)
    } catch (e: SearchUnavailableException) {
        emptyList()
    }

    /** [resolveAlbum]'s first three rules. */
    private fun pickAlbum(found: AlbumSearch.Answered, artist: String): AlbumSummary? {
        val top = found.topAlbum?.takeIf { it.artist.isNotBlank() && artistsOverlap(it.artist, artist) }
        if (top != null) {
            // An album named after its lead single (Lover, After Hours): the top card is
            // often the single. Open the album when the shelf has it; a track tagged with
            // the single's own title still opens the single.
            if (top.releaseType.equals("Single", ignoreCase = true)) {
                found.shelf.firstOrNull {
                    !it.releaseType.equals("Single", ignoreCase = true) &&
                        it.title.equals(top.title, ignoreCase = true) &&
                        artistsOverlap(it.artist, artist)
                }?.let { return it }
            }
            return top
        }
        val albums = found.shelf
        if (albums.isEmpty()) return null
        return albums.firstOrNull { artistsOverlap(it.artist, artist) } ?: albums.first()
    }

    /** Either name contains the other, ignoring case: "Joey Bada$$" and "Joey Bada$$ feat. X". */
    private fun artistsOverlap(candidate: String, wanted: String): Boolean =
        candidate.contains(wanted, ignoreCase = true) || wanted.contains(candidate, ignoreCase = true)

    /**
     * Resolve an artist name to its YouTube Music browse identity. Runs an
     * artists-filtered search and returns the top [ArtistSummary] that
     * actually names [name] (browseId, name, avatar), or null when the name
     * is blank / no artist on the shelf matches it / on failure.
     *
     * Used by the Now Playing "tap track → artist profile" flow, where the
     * playing [com.stash.core.model.Track] carries only an artist NAME, not a
     * browseId. The name is passed raw (YT search handles multi-artist and
     * band-name credits); parsing reuses [parseArtistsShelf].
     *
     * The match guard matters: the shelf's FIRST artist is not always the
     * searched one (a bigger namesake, a bandmate's solo page, a tribute
     * act), and opening that profile shows an unrelated artist whose
     * Popular shelf doesn't even contain the song the user came from
     * (#666). [resolveAlbum] already refuses an unmatched top card the
     * same way; callers here all handle null with a "couldn't find this
     * artist" message, which beats confidently opening the wrong page.
     */
    suspend fun resolveArtist(name: String): ArtistSummary? {
        if (name.isBlank()) return null
        val response = innerTubeClient.search(name, params = ARTISTS_FILTER) ?: return null
        return selectArtist(artistsOnShelf(response), name)
    }

    /**
     * The artist named [name] that the song [videoId] is credited to: the page YouTube Music itself opens from
     * that song. Two artists can share a name (a 1969 band and a 2024 one), and a search by name alone opens
     * whichever YouTube lists first; the song knows which one made it. Null when the song credits no artist page
     * of that name (a plain upload, a mismatched video): the caller then searches by name.
     */
    suspend fun resolveArtistOfSong(videoId: String, name: String): ArtistSummary? {
        if (videoId.isBlank() || name.isBlank()) return null
        val response = innerTubeClient.next(videoId) ?: return null
        val song = LinkResponseParser.song(response)?.takeIf { it.videoId == videoId } ?: return null
        return exactArtist(song.artists.map { (id, credited) -> ArtistSummary(id, credited, null) }, name)
    }

    /**
     * Look an artist name up for a caller that remembers the answer (Home's "New from your artists"): the same
     * artists-filtered search and name guard as [resolveArtist], but three-way ([ArtistLookup]), so "answered, no
     * such artist" can be remembered while "no answer" is retried, and saying whether the match is exact
     * ([ArtistLookup.Found.exact]): a loose one ("Bon" in "Bon Iver") is the caller's to confirm.
     */
    suspend fun lookUpArtist(name: String): ArtistLookup {
        if (name.isBlank()) return ArtistLookup.NotFound
        val outcome = innerTubeClient.searchWithStatus(name, params = ARTISTS_FILTER)
        val body = outcome.body ?: return ArtistLookup.NoAnswer
        val candidates = artistsOnShelf(body)
        exactArtist(candidates, name)?.let { return ArtistLookup.Found(it, exact = true) }
        return selectArtist(candidates, name)?.let { ArtistLookup.Found(it, exact = false) } ?: ArtistLookup.NotFound
    }

    /**
     * Resolve an artist name to its official photo for the artist-photo
     * backfill. Same artists-filtered search — and the same name-match
     * guard, so the worker never stamps an unrelated artist's photo — as
     * [resolveArtist], but returns a tri-state [ArtistPhotoResolution] so
     * the worker can distinguish a GENUINE "no avatar" answer (stamp the
     * permanent sentinel) from a request that never got an answer (retry
     * on the next pass, like `ArtBackfillWorker`).
     */
    suspend fun resolveArtistPhoto(name: String): ArtistPhotoResolution {
        if (name.isBlank()) return ArtistPhotoResolution.NoAvatar
        val outcome = innerTubeClient.searchWithStatus(name, params = ARTISTS_FILTER)
        if (outcome.body == null) return ArtistPhotoResolution.Failed
        val artist = selectArtist(artistsOnShelf(outcome.body), name)
        return if (artist != null) {
            ArtistPhotoResolution.Resolved(avatarUrl = artist.avatarUrl)
        } else {
            ArtistPhotoResolution.NoAvatar
        }
    }

    /** Every [ArtistSummary] on an artists-filtered search response, in shelf order. */
    private fun artistsOnShelf(response: JsonObject): List<ArtistSummary> {
        val shelves = response.navigatePath(
            "contents", "tabbedSearchResultsRenderer", "tabs",
        )?.firstArray()?.firstOrNull()?.asObject()
            ?.navigatePath("tabRenderer", "content", "sectionListRenderer", "contents")
            ?.asArray()
            ?: return emptyList()
        return shelves.flatMap { shelf ->
            shelf.asObject()?.get("musicShelfRenderer")?.asObject()
                ?.let { parseArtistsShelf(it) }
                .orEmpty()
        }
    }

    /**
     * The first of [candidates] that names [wanted]: the whole credit first,
     * since a name can hold a comma ("Peter, Bjorn and John" split into credits
     * names a "Peter" who may be on the shelf too), then credit part by
     * credit part so the primary act of a joint credit ("A, B", "A feat. B")
     * is preferred over a featured one. Exact (canonicalised) name equality
     * is tried for every part before the looser either-contains-the-other
     * overlap [artistsOverlap] uses for albums. Null when nobody on the
     * shelf matches — an honest "not found", never the unrelated top hit.
     */
    private fun selectArtist(candidates: List<ArtistSummary>, wanted: String): ArtistSummary? {
        if (candidates.isEmpty()) return null
        exactArtist(candidates, wanted)?.let { return it }
        val candidateKeys = candidates.map { artistMatchKey(it.name) }
        val wantedParts = wantedArtistKeys(wanted)
        for (part in wantedParts) {
            val overlap = candidateKeys.indexOfFirst { key ->
                key.length >= 3 && part.length >= 3 && (key.contains(part) || part.contains(key))
            }
            if (overlap >= 0) return candidates[overlap]
        }
        Log.d(
            TAG,
            "resolveArtist: no artist on the shelf matches '$wanted' " +
                "(top was '${candidates.first().name}') — not opening an unrelated profile",
        )
        return null
    }

    /** [selectArtist]'s first pass alone: the first of [candidates] whose name equals [wanted] or one of its credits. */
    private fun exactArtist(candidates: List<ArtistSummary>, wanted: String): ArtistSummary? {
        val candidateKeys = candidates.map { artistMatchKey(it.name) }
        for (part in wantedArtistKeys(wanted)) {
            val exact = candidateKeys.indexOf(part)
            if (exact >= 0) return candidates[exact]
        }
        return null
    }

    /** [wanted] whole, then credit by credit, as [artistMatchKey]s. */
    private fun wantedArtistKeys(wanted: String): List<String> =
        (listOf(wanted) + wanted.splitArtistCredits()).map { artistMatchKey(it) }.filter { it.isNotEmpty() }.distinct()

    /**
     * Canonical key for artist-name equality: case- and diacritic-folded
     * ([com.stash.core.common.extensions.toCanonical] also drops feat./ft.
     * tags and bracketed asides), then punctuation removed so "AC/DC" and
     * "AC DC" agree. Unicode letters are kept — a key built from ASCII
     * alone would erase non-Latin names entirely and never match them.
     */
    private fun artistMatchKey(raw: String): String =
        raw.toCanonical()
            .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    /**
     * Fetch a YouTube Music artist browse page in one round-trip and parse it
     * into an [ArtistProfile].
     *
     * The browse response for an artist channel (browseId starting with `UC`
     * or `MPLAUC`) contains:
     *   - `header.musicImmersiveHeaderRenderer` — name, avatar, monthly audience.
     *   - A single `singleColumnBrowseResultsRenderer` tab holding a mix of
     *     `musicShelfRenderer` (Popular) and `musicCarouselShelfRenderer`
     *     (Albums, Singles, "Fans also like") sections.
     *
     * Missing shelves surface as empty lists so the UI can render without
     * branching on null. A null InnerTube response (e.g. network failure)
     * yields an [ArtistProfile] with empty name / empty shelves — callers
     * should treat a blank name as a "retry" signal.
     *
     * @param browseId Either a raw channel ID (`UC…`) or an `MPLAUC…` music-
     *   channel variant. Normalized to the bare channel form for cache-key
     *   stability per spec §8.
     * @return A populated [ArtistProfile]; shelves that the real response
     *   lacks are empty lists.
     */
    suspend fun getArtist(browseId: String): ArtistProfile = artistPage(browseId, followViewAll = true)

    /**
     * The artist's page as one browse, never its "View all" grids: the Albums
     * and Singles carousels as they come, about ten of each, led by the newest.
     * Enough for anything that only wants an artist's newest releases (Home's
     * "New from your artists"), at a third of [getArtist]'s requests. Same
     * parsing and the same blank-name "no answer" profile as [getArtist].
     */
    suspend fun getArtistPage(browseId: String): ArtistProfile = artistPage(browseId, followViewAll = false)

    /** [getArtist] and [getArtistPage]: [followViewAll] fetches the carousels' full grids too. */
    private suspend fun artistPage(browseId: String, followViewAll: Boolean): ArtistProfile {
        val normalized = normalizeArtistBrowseId(browseId)
        val response = innerTubeClient.browse(normalized)
            ?: return emptyArtistProfile(normalized)

        val header = response["header"]?.asObject()
            ?.get("musicImmersiveHeaderRenderer")?.asObject()
        val name = header?.navigatePath("title", "runs")?.firstArray()
            ?.firstOrNull()?.asObject()?.get("text")?.asString() ?: ""
        // Pick the largest thumbnail by explicit width — InnerTube's ordering
        // isn't guaranteed across locales — then run it through the shared
        // [ArtUrlUpgrader] so lh3 CDN URLs are normalized to its target size
        // (currently 1024×1024, matching every other art surface in the app —
        // don't restate the number here, it has already moved once).
        val avatarUrl = header?.navigatePath(
            "thumbnail", "musicThumbnailRenderer", "thumbnail", "thumbnails",
        )?.asArray()
            ?.maxByOrNull { it.asObject()?.get("width")?.asString()?.toIntOrNull() ?: 0 }
            ?.asObject()?.get("url")?.asString()
            ?.let { com.stash.core.common.ArtUrlUpgrader.upgrade(it) }
        // Kept for cache compatibility only (see ArtistProfile.subscribersText): never shown.
        val subscribersText = header?.navigatePath(
            "subscriptionButton", "subscribeButtonRenderer",
            "subscriberCountText", "runs",
        )?.firstArray()?.firstOrNull()?.asObject()?.get("text")?.asString()
        // The listener count the page shows when Spotify has none: YouTube's monthly audience.
        val monthlyAudience = header?.let { parseMonthlyAudience(it) }

        val sections = response.navigatePath(
            "contents", "singleColumnBrowseResultsRenderer", "tabs",
        )?.firstArray()?.firstOrNull()?.asObject()
            ?.navigatePath("tabRenderer", "content", "sectionListRenderer", "contents")
            ?.asArray()
            ?: return emptyArtistProfile(normalized, name, avatarUrl, subscribersText, monthlyAudience)

        var popular = emptyList<TrackSummary>()
        var albums = emptyList<AlbumSummary>()
        var singles = emptyList<AlbumSummary>()
        var related = emptyList<ArtistSummary>()

        // YT Music caps the artist-page carousels at ~10 items. When the
        // artist has more, the carousel header carries a "More" button
        // whose browseId points to a dedicated grid page. We capture
        // those ids during the carousel walk and follow them in a
        // second pass (post-loop) to replace truncated carousels with
        // the full discography.
        var albumsMore: CarouselMore? = null
        var singlesMore: CarouselMore? = null

        // Parsers live in ArtistResponseParser.kt as top-level internal funcs.
        for (section in sections) {
            val obj = section.asObject() ?: continue
            obj["musicShelfRenderer"]?.asObject()?.let { shelf ->
                // Structural match: take the first musicShelfRenderer that
                // produces non-empty track rows. Title matching breaks when
                // YouTube Music labels the shelf "Songs" (or leaves it blank)
                // instead of "Popular" — which is common in production.
                if (popular.isEmpty()) {
                    val parsed = parseTracksFromShelf(shelf).take(10)
                    if (parsed.isNotEmpty()) popular = parsed
                }
            }
            obj["musicCarouselShelfRenderer"]?.asObject()?.let { carousel ->
                val title = carousel.navigatePath(
                    "header", "musicCarouselShelfBasicHeaderRenderer",
                    "title", "runs",
                )?.firstArray()?.firstOrNull()?.asObject()
                    ?.get("text")?.asString().orEmpty()
                when {
                    title.equals("Albums", ignoreCase = true) -> {
                        albums = parseAlbumsCarousel(carousel)
                        albumsMore = parseCarouselMore(carousel)
                    }
                    // `contains("Singles")` subsumes both the stand-alone
                    // "Singles" shelf and the combined "Singles and EPs"
                    // shelf that InnerTube A/B-ships; the `contains("EPs")`
                    // arm guards against an EP-only locale variant. If both
                    // arrive on the same page, defensively merge them rather
                    // than clobber the first shelf we saw.
                    title.contains("Singles", ignoreCase = true) ||
                        title.contains("EPs", ignoreCase = true) -> {
                        singles = singles + parseAlbumsCarousel(carousel)
                        if (singlesMore == null) {
                            singlesMore = parseCarouselMore(carousel)
                        }
                    }
                    // YouTube Music renamed the shelf "Fans might also like" (seen 2026-10-31); match the part that stayed.
                    title.contains("also like", ignoreCase = true) ->
                        related = parseArtistsCarousel(carousel)
                    // Surface locale regressions (e.g. a translated "Albumes"
                    // or a new shelf we don't dispatch yet) in logs instead of
                    // silently producing an empty shelf.
                    else -> Log.d(TAG, "getArtist: unknown carousel '$title' — skipped")
                }
            }
        }

        // Follow the carousel "View all" links to replace the truncated
        // ~10-card inline lists with the full discography grid. Best-
        // effort — if the second browse fails or returns an unparseable
        // shape, we keep the carousel result and log. Singles + albums
        // each take their own browse call (~50KB each), so the cost is
        // ~2 extra HTTP requests per artist page load. Worth it: this is
        // the only way to surface artists with > 10 albums (Drake, etc).
        if (!followViewAll) {
            albumsMore = null
            singlesMore = null
        }
        albumsMore?.let { more ->
            runCatching {
                innerTubeClient.browse(more.browseId, more.params)?.let { gridResponse ->
                    val full = parseAlbumsGridResponse(gridResponse)
                    if (full.isNotEmpty()) {
                        Log.d(TAG, "getArtist: albums grid expanded ${albums.size} -> ${full.size} (params=${more.params != null})")
                        albums = full
                    }
                }
            }.onFailure { Log.w(TAG, "getArtist: albums-more fetch failed: ${it.message}") }
        }
        singlesMore?.let { more ->
            runCatching {
                innerTubeClient.browse(more.browseId, more.params)?.let { gridResponse ->
                    val full = parseAlbumsGridResponse(gridResponse)
                    if (full.isNotEmpty()) {
                        Log.d(TAG, "getArtist: singles grid expanded ${singles.size} -> ${full.size} (params=${more.params != null})")
                        singles = full
                    }
                }
            }.onFailure { Log.w(TAG, "getArtist: singles-more fetch failed: ${it.message}") }
        }

        Log.d(
            TAG,
            "getArtist('$normalized'): name='$name' popular=${popular.size} " +
                "albums=${albums.size} singles=${singles.size} related=${related.size}",
        )
        return ArtistProfile(
            id = normalized,
            name = name,
            avatarUrl = avatarUrl,
            subscribersText = subscribersText,
            popular = popular,
            albums = albums,
            singles = singles,
            related = related,
            monthlyAudience = monthlyAudience,
        )
    }

    /** Builds a shelf-less [ArtistProfile] for error / partial-response paths. */
    private fun emptyArtistProfile(
        id: String,
        name: String = "",
        avatarUrl: String? = null,
        subscribersText: String? = null,
        monthlyAudience: Long? = null,
    ): ArtistProfile = ArtistProfile(
        id = id,
        name = name,
        avatarUrl = avatarUrl,
        subscribersText = subscribersText,
        popular = emptyList(),
        albums = emptyList(),
        singles = emptyList(),
        related = emptyList(),
        monthlyAudience = monthlyAudience,
    )

    /**
     * Fetch a YouTube Music album browse page in one round-trip and parse it
     * into an [AlbumDetail].
     *
     * The browse response for an album ([browseId] starts with `MPREb_`)
     * contains:
     *   - `header.musicDetailHeaderRenderer` — title, subtitle (artist + year),
     *     and cover art.
     *   - A single `singleColumnBrowseResultsRenderer` tab holding the
     *     tracklist (`musicShelfRenderer`) followed by the "More by this
     *     artist" row (`musicCarouselShelfRenderer`).
     *
     * Missing shelves surface as empty lists so the UI can still render the
     * hero from nav args + a "No tracks available" message when the tracklist
     * is region-blocked. A null InnerTube response (e.g. network failure)
     * yields an [AlbumDetail] with a blank title / empty shelves — callers
     * should treat a blank title as a retry signal.
     *
     * @param browseId The album browseId (e.g. `MPREb_…`).
     * @return A populated [AlbumDetail]; shelves the real response lacks are
     *   returned as empty lists.
     */
    suspend fun getAlbum(browseId: String): AlbumDetail {
        val response = innerTubeClient.browse(browseId)
            ?: return AlbumDetail(
                id = browseId,
                title = "",
                artist = "",
                artistId = null,
                thumbnailUrl = null,
                year = null,
                tracks = emptyList(),
                moreByArtist = emptyList(),
            )
        return AlbumResponseParser.parse(browseId, response)
    }

    /**
     * A playlist's name, maker and cover (a pasted playlist link's preview), or null when its page can't be read. An album's
     * own playlist (`OLAK5uy_…`) has no such header: [albumOfPlaylist] finds its album instead.
     */
    suspend fun getPlaylistHeader(playlistId: String): YTPlaylistHeader? {
        val browseId = if (playlistId.startsWith("VL")) playlistId else "VL$playlistId"
        val response = innerTubeClient.browse(browseId) ?: return null
        return LinkResponseParser.playlistHeader(response)
    }

    /**
     * A YouTube Music playlist as the album page shows one ([com.stash.data.ytmusic.model.AlbumSource.YOUTUBE_PLAYLIST]):
     * its name, maker and cover from the page's header ([LinkResponseParser.playlistHeader]) and its songs from the
     * same browse ([parseTracksFromBrowse], the parser sync uses), continued for up to [PLAYLIST_PAGE_MAX_PAGES]
     * pages (a radio-style `VLRD…` playlist: its first page only). Each song keeps its own album. A browse that
     * didn't answer comes back as a blank, song-less playlist, as [getAlbum] answers a failed album.
     */
    suspend fun getPlaylistAlbum(playlistId: String): AlbumDetail {
        val browseId = if (playlistId.startsWith("VL")) playlistId else "VL$playlistId"
        val response = innerTubeClient.browse(browseId)
            ?: return AlbumDetail(browseId, "", "", null, null, null, emptyList(), emptyList())
        val header = LinkResponseParser.playlistHeader(response)
        val radio = browseId.startsWith("VLRD")
        val tracks = paginateBrowse(response, maxPages = if (radio) RADIO_MAX_PAGES else PLAYLIST_PAGE_MAX_PAGES) { page ->
            val isContinuation = page["continuationContents"] != null || page["onResponseReceivedActions"] != null
            if (isContinuation) parseContinuationPage(page) else parseTracksFromBrowse(page)
        }.items
        return AlbumDetail(
            id = browseId,
            title = header?.title.orEmpty(),
            artist = header?.author.orEmpty(),
            artistId = null,
            thumbnailUrl = header?.thumbnailUrl,
            year = null,
            tracks = tracks.map { t ->
                TrackSummary(
                    videoId = t.videoId,
                    title = t.title,
                    artist = t.artists,
                    album = t.album,
                    durationSeconds = (t.durationMs ?: 0L) / 1000.0,
                    thumbnailUrl = t.thumbnailUrl,
                    explicit = t.explicit,
                    musicVideoType = t.musicVideoType?.name,
                )
            },
            moreByArtist = emptyList(),
        )
    }

    /**
     * Starts a YouTube Music station from [videoId] and returns its first page
     * ([RadioQueueParser]). `playlistId` defaults to `RDAMVM<videoId>`, the id the web
     * player uses for a song's own radio; an artist's station passes the `RDEM…` id and
     * its `params` from [artistRadioEndpoint] instead.
     *
     * Null when YouTube didn't answer or the answer had no queue panel. An *empty* page
     * is a normal answer (a station that offers nothing); the caller decides what to tell
     * the listener. Personalised by the account when one is connected, generic when not.
     */
    suspend fun startRadio(
        videoId: String,
        playlistId: String = "RDAMVM$videoId",
        params: String? = null,
    ): RadioQueuePage? {
        val response = innerTubeClient.nextQueue(videoId = videoId, playlistId = playlistId, params = params)
            ?: return null
        return RadioQueueParser.page(response).takeIf { it.tracks.isNotEmpty() || it.continuation != null }
    }

    /**
     * The next page of a station already running ([RadioQueuePage.continuation]). Null
     * when YouTube didn't answer; a page with no tracks and no continuation is the
     * station's end.
     */
    suspend fun continueRadio(continuation: String): RadioQueuePage? {
        val response = innerTubeClient.nextQueue(continuation = continuation) ?: return null
        return RadioQueueParser.page(response)
    }

    /**
     * An artist's own station: the "Radio" play button on their page carries the `RDEM…`
     * playlist id and often a `params` that scopes it. Read from a plain
     * [getArtistPage] answer, so a station built from an artist profile costs one call.
     *
     * @return the seed the station needs (videoId, playlistId, params), or null when the
     *   page offers no radio button.
     */
    suspend fun artistRadioEndpoint(browseId: String): ArtistRadioEndpoint? {
        val response = innerTubeClient.browse(browseId) ?: return null
        return ArtistRadioEndpoint.from(response)
    }

    /**
     * The songs YouTube Music relates to [videoId] (its watch page's "Related" tab, "You might also like" first):
     * `next(videoId)`, then a browse of the tab found by its `MPTRt_` id ([RelatedResponseParser]). Works signed out;
     * signed in, the request carries the account like every other and the answer may be personal. Null when either
     * call didn't answer, and when the watch page has no Related tab: YouTube moving or renaming it would otherwise
     * read as every song having no related songs, an answer Home would keep for the day. The tabs seen are logged.
     */
    suspend fun getRelatedSongs(videoId: String): List<TrackSummary>? {
        val next = innerTubeClient.next(videoId) ?: return null
        val relatedId = RelatedResponseParser.relatedBrowseId(next) ?: run {
            Log.w(TAG, "no Related (${RelatedResponseParser.RELATED_PREFIX}) tab for $videoId among ${RelatedResponseParser.tabIds(next)}")
            return null
        }
        val related = innerTubeClient.browse(relatedId) ?: return null
        return RelatedResponseParser.songs(related)
    }

    /**
     * YouTube Music's "Moods & moments" and "Genres" tiles ([MoodsResponseParser.grids]): one browse of
     * `FEmusic_moods_and_genres` holds both. Works signed out. Null when YouTube didn't answer; a grid is empty when
     * it answered without it.
     */
    suspend fun getMoodGrids(): MoodGrids? {
        val response = innerTubeClient.browse(BROWSE_MOODS_AND_GENRES) ?: return null
        return MoodsResponseParser.grids(response)
    }

    /**
     * A mood's or a genre's page ([MoodsResponseParser.page]): one browse of `FEmusic_moods_and_genres_category` with
     * the tile's [params]. Null when YouTube didn't answer.
     */
    suspend fun getMoodPage(params: String, title: String): MoodPage? {
        val response = innerTubeClient.browse(MoodsResponseParser.CATEGORY_BROWSE_ID, params) ?: return null
        return MoodsResponseParser.page(response, fallbackTitle = title)
    }

    /** The album (`MPREb_…`) an album's own playlist (`OLAK5uy_…`) is of, or null. */
    suspend fun albumOfPlaylist(playlistId: String): String? {
        val browseId = if (playlistId.startsWith("VL")) playlistId else "VL$playlistId"
        val response = innerTubeClient.browse(browseId) ?: return null
        return LinkResponseParser.albumBrowseId(response)
    }

    /** One song by its video id (a pasted `watch?v=` or `youtu.be` link), or null when YouTube Music doesn't show it. */
    suspend fun getSong(videoId: String): YTSong? {
        val response = innerTubeClient.next(videoId) ?: return null
        return LinkResponseParser.song(response)?.takeIf { it.videoId == videoId }
    }

    // `normalizeArtistBrowseId` lives as a top-level `internal` fun in
    // [ResponseParserHelpers.kt] so unit tests can exercise it directly
    // without reflection; this file calls it below in [getArtist].

    // ── InnerTube response parsers ───────────────────────────────────────

    /**
     * Extracts tracks from a browse response.
     *
     * Tries two renderer paths:
     * 1. **twoColumnBrowseResultsRenderer** (playlist pages via `VL{playlistId}`) —
     *    tracks live under `secondaryContents -> sectionListRenderer -> contents[0]
     *    -> musicPlaylistShelfRenderer -> contents`. This matches the path used by
     *    ytmusicapi's `get_playlist()`.
     * 2. **singleColumnBrowseResultsRenderer** (liked songs, home page) —
     *    tracks live under `tabs[0] -> tabRenderer -> content -> sectionListRenderer
     *    -> contents -> musicShelfRenderer -> contents`.
     */
    private fun parseTracksFromBrowse(response: JsonObject): List<YTMusicTrack> {
        val tracks = mutableListOf<YTMusicTrack>()

        // Path 1 (playlist pages): twoColumnBrowseResultsRenderer -> secondaryContents
        // -> sectionListRenderer -> contents[0] -> musicPlaylistShelfRenderer -> contents
        // This is the path ytmusicapi uses for get_playlist().
        val twoColumnShelf = response.navigatePath(
            "contents", "twoColumnBrowseResultsRenderer",
            "secondaryContents", "sectionListRenderer", "contents",
        )?.asArray()?.firstOrNull()?.asObject()
            ?.get("musicPlaylistShelfRenderer")?.asObject()

        if (twoColumnShelf != null) {
            val items = twoColumnShelf["contents"]?.asArray()
            if (items == null) {
                Log.d(
                    TAG,
                    "parseTracksFromBrowse: twoColumn path — shelf present but no 'contents' " +
                        "array; shelf keys=${twoColumnShelf.keys}",
                )
                return emptyList()
            }
            var skipped = 0
            for (item in items) {
                val obj = item.asObject()
                val renderer = obj?.get("musicResponsiveListItemRenderer")?.asObject()
                if (renderer == null) {
                    skipped++
                    continue
                }
                val parsed = parseTrackFromRenderer(renderer)
                if (parsed != null) tracks.add(parsed) else skipped++
            }
            Log.d(
                TAG,
                "parseTracksFromBrowse: twoColumn path parsed=${tracks.size} skipped=$skipped " +
                    "rawItems=${items.size}",
            )
            return tracks
        }

        // Path 2 (home page, liked songs): singleColumnBrowseResultsRenderer -> tabs[0]
        // -> tabRenderer -> content -> sectionListRenderer -> contents -> musicShelfRenderer
        val sections = response.navigatePath(
            "contents",
            "singleColumnBrowseResultsRenderer",
            "tabs",
        )?.firstArray()?.firstOrNull()
            ?.asObject()
            ?.navigatePath("tabRenderer", "content", "sectionListRenderer", "contents")
            ?.asArray()

        if (sections != null) {
            Log.d(TAG, "parseTracksFromBrowse: using singleColumnBrowseResultsRenderer path")
            for (section in sections) {
                val shelf = section.asObject()?.get("musicShelfRenderer")?.asObject() ?: continue
                val items = shelf["contents"]?.asArray() ?: continue
                for (item in items) {
                    val renderer = item.asObject()
                        ?.get("musicResponsiveListItemRenderer")?.asObject()
                        ?: continue
                    parseTrackFromRenderer(renderer)?.let { tracks.add(it) }
                }
            }
            Log.d(TAG, "parseTracksFromBrowse: found ${tracks.size} tracks (singleColumn path)")
            return tracks
        }

        Log.w(
            TAG,
            "parseTracksFromBrowse: NEITHER shelf path matched. Top-level keys=${response.keys}",
        )
        return tracks
    }

    /**
     * Parses a single track from a `musicResponsiveListItemRenderer`.
     *
     * The videoId is extracted from `playlistItemData` or `overlay` -> `musicItemThumbnailOverlayRenderer`.
     * Title and artist info come from `flexColumns`.
     */
    private fun parseTrackFromRenderer(renderer: JsonObject): YTMusicTrack? {
        // Extract video ID from playlistItemData or overlay
        val videoId = renderer["playlistItemData"]?.asObject()
            ?.get("videoId")?.asString()
            ?: renderer.navigatePath(
                "overlay",
                "musicItemThumbnailOverlayRenderer",
                "content",
                "musicPlayButtonRenderer",
                "playNavigationEndpoint",
                "watchEndpoint",
                "videoId",
            )?.asString()
            ?: return null

        // Extract title from first flex column
        val flexColumns = renderer["flexColumns"]?.asArray() ?: return null
        val title = flexColumns.getOrNull(0)?.asObject()
            ?.navigatePath(
                "musicResponsiveListItemFlexColumnRenderer",
                "text",
                "runs",
            )?.firstArray()?.firstOrNull()
            ?.asObject()?.get("text")?.asString()
            ?: return null

        // Extract artist(s) from second flex column
        val artistRuns = flexColumns.getOrNull(1)?.asObject()
            ?.navigatePath(
                "musicResponsiveListItemFlexColumnRenderer",
                "text",
                "runs",
            )?.asArray()
        val artists = artistRuns
            ?.mapNotNull { it.asObject()?.get("text")?.asString() }
            ?.filterNot { it == " & " || it == ", " || it == " x " }
            ?.joinToString(", ")
            ?: ""

        // Extract album from third flex column (if present)
        val album = flexColumns.getOrNull(2)?.asObject()
            ?.navigatePath(
                "musicResponsiveListItemFlexColumnRenderer",
                "text",
                "runs",
            )?.firstArray()?.firstOrNull()
            ?.asObject()?.get("text")?.asString()

        // Extract thumbnail — pick the largest available by width, then
        // upgrade the CDN URL to request high-res (see ArtUrlUpgrader).
        val thumbnails = renderer.navigatePath("thumbnail", "musicThumbnailRenderer", "thumbnail", "thumbnails")
            ?.firstArray()
        val thumbnailUrl = com.stash.core.common.ArtUrlUpgrader.upgrade(
            thumbnails?.maxByOrNull {
                it.asObject()?.get("width")?.asString()?.toIntOrNull() ?: 0
            }?.asObject()?.get("url")?.asString()
        )

        // Extract duration from fixedColumns if available
        val durationText = renderer["fixedColumns"]?.asArray()
            ?.firstOrNull()?.asObject()
            ?.navigatePath(
                "musicResponsiveListItemFixedColumnRenderer",
                "text",
                "runs",
            )?.firstArray()?.firstOrNull()
            ?.asObject()?.get("text")?.asString()
        val durationMs = parseDurationToMs(durationText)

        // InnerTube's authoritative video-type enum. Same renderer path as
        // [InnerTubeSearchExecutor.parseRenderer]; drives Mode B canonicalization
        // — a YT library import carrying MUSIC_VIDEO_TYPE_OMV triggers a search
        // for the ATV equivalent so users get studio audio instead of MV audio.
        val musicVideoType = MusicVideoType.fromInnerTube(
            renderer.navigatePath(
                "overlay", "musicItemThumbnailOverlayRenderer", "content",
                "musicPlayButtonRenderer", "playNavigationEndpoint",
                "watchEndpoint", "watchEndpointMusicSupportedConfigs",
                "watchEndpointMusicConfig", "musicVideoType",
            )?.asString(),
        )

        return YTMusicTrack(
            videoId = videoId,
            title = title,
            artists = artists,
            album = album,
            durationMs = durationMs,
            thumbnailUrl = thumbnailUrl,
            musicVideoType = musicVideoType,
            // Playlist and Liked Music rows carry the same badge as search rows;
            // synced, it tells the matchers this song is the explicit original.
            explicit = explicitFromBadge(renderer),
        )
    }

    /**
     * Extracts mix/playlist items from the YouTube Music home feed response.
     *
     * Looks for `musicCarouselShelfRenderer` sections and parses
     * `musicTwoRowItemRenderer` items that have a playlist navigation endpoint.
     */
    /**
     * The home feed's section list: under the first tab on page one, under
     * `continuationContents.sectionListContinuation` on the pages after it.
     */
    private fun homeSectionList(response: JsonObject): JsonObject? =
        response.navigatePath(
            "contents",
            "singleColumnBrowseResultsRenderer",
            "tabs",
        )?.firstArray()?.firstOrNull()
            ?.asObject()
            ?.navigatePath("tabRenderer", "content", "sectionListRenderer")
            ?.asObject()
            ?: response.navigatePath("continuationContents", "sectionListContinuation")?.asObject()

    /** The next home-feed page's token, in either of the two places YouTube puts it; null at the end. */
    private fun homeContinuationToken(response: JsonObject): String? {
        val list = homeSectionList(response) ?: return null
        return list["continuations"]?.asArray()?.firstOrNull()?.asObject()
            ?.navigatePath("nextContinuationData", "continuation")?.asString()
            ?: list["contents"]?.asArray()?.lastOrNull()?.asObject()
                ?.navigatePath("continuationItemRenderer", "continuationEndpoint", "continuationCommand", "token")
                ?.asString()
    }

    private fun parseMixesFromHome(response: JsonObject): List<YTMusicPlaylist> {
        val playlists = mutableListOf<YTMusicPlaylist>()

        val sections = homeSectionList(response)?.get("contents")?.asArray() ?: return emptyList()

        for (section in sections) {
            val carousel = section.asObject()
                ?.get("musicCarouselShelfRenderer")?.asObject()
                ?: continue
            val items = carousel["contents"]?.asArray() ?: continue

            for (item in items) {
                val twoRowRenderer = item.asObject()
                    ?.get("musicTwoRowItemRenderer")?.asObject()
                    ?: continue

                val playlistId = twoRowRenderer.navigatePath(
                    "navigationEndpoint",
                    "watchPlaylistEndpoint",
                    "playlistId",
                )?.asString()
                    ?: twoRowRenderer.navigatePath(
                        "navigationEndpoint",
                        "browseEndpoint",
                        "browseId",
                    )?.asString()
                    ?: continue

                val title = twoRowRenderer["title"]?.asObject()
                    ?.get("runs")?.asArray()
                    ?.firstOrNull()?.asObject()
                    ?.get("text")?.asString()
                    ?: continue

                // Filter: only accept algorithmic mix playlists (Discover/Daily/Supermix/
                // Replay/Archive/New Release). Reject albums (MPRE*), channels (UC*),
                // and community/user playlists (VLPL*, PL*, OLAK5uy_*).
                if (!isAllowedMixPlaylist(playlistId)) {
                    Log.d(TAG, "parseMixesFromHome: skipping non-mix '$title' (id=$playlistId)")
                    continue
                }

                val thumbnailUrl = twoRowRenderer.navigatePath(
                    "thumbnailRenderer",
                    "musicThumbnailRenderer",
                    "thumbnail",
                    "thumbnails",
                )?.firstArray()?.lastOrNull()
                    ?.asObject()?.get("url")?.asString()

                // Extract track count from subtitle if available
                val subtitleText = twoRowRenderer["subtitle"]?.asObject()
                    ?.get("runs")?.asArray()
                    ?.mapNotNull { it.asObject()?.get("text")?.asString() }
                    ?.joinToString("")
                val trackCount = subtitleText?.let { TRACK_COUNT_REGEX.find(it) }
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()

                playlists.add(
                    YTMusicPlaylist(
                        playlistId = playlistId,
                        title = title,
                        thumbnailUrl = thumbnailUrl,
                        trackCount = trackCount,
                    )
                )
            }
        }

        return playlists
    }

    /**
     * Extracts user-library playlists from the `FEmusic_liked_playlists`
     * browse response.
     *
     * The Library → Playlists tab typically renders either:
     *  - A `gridRenderer` (newer web client): flat grid of
     *    `musicTwoRowItemRenderer` items.
     *  - A `musicShelfRenderer` (older / mobile clients): list of
     *    `musicResponsiveListItemRenderer` items.
     *
     * We walk every tab → section → contents and try both shapes on each
     * container, collecting whatever works. Built-in playlists (Liked
     * Music, Episodes for Later) and non-playlist cards (the "New
     * playlist" tile) are filtered out by browseId prefix.
     */
    private fun parseUserPlaylists(response: JsonObject): List<YTMusicPlaylist> {
        val playlists = mutableListOf<YTMusicPlaylist>()
        val seenIds = mutableSetOf<String>()

        val tabs = response.navigatePath(
            "contents", "singleColumnBrowseResultsRenderer", "tabs",
        )?.asArray() ?: return emptyList()

        for (tab in tabs) {
            val sections = tab.asObject()
                ?.navigatePath("tabRenderer", "content", "sectionListRenderer", "contents")
                ?.asArray()
                ?: continue

            for (section in sections) {
                val sectionObj = section.asObject() ?: continue

                // Collect candidate item arrays from either shape.
                val gridItems = sectionObj
                    .get("gridRenderer")?.asObject()
                    ?.get("items")?.asArray()
                val itemSectionGridItems = sectionObj
                    .get("itemSectionRenderer")?.asObject()
                    ?.get("contents")?.asArray()
                    ?.firstOrNull()?.asObject()
                    ?.get("gridRenderer")?.asObject()
                    ?.get("items")?.asArray()
                val musicShelfItems = sectionObj
                    .get("musicShelfRenderer")?.asObject()
                    ?.get("contents")?.asArray()

                val items = gridItems ?: itemSectionGridItems ?: musicShelfItems ?: continue

                for (item in items) {
                    val renderer = item.asObject()
                        ?.get("musicTwoRowItemRenderer")?.asObject()
                        ?: item.asObject()
                            ?.get("musicResponsiveListItemRenderer")?.asObject()
                        ?: continue

                    val playlist = parseSinglePlaylistFromTwoRowRenderer(renderer) ?: continue
                    if (!seenIds.add(playlist.playlistId)) continue
                    playlists.add(playlist)
                }
            }
        }

        Log.d(TAG, "parseUserPlaylists: found ${playlists.size} library playlists")
        return playlists
    }

    /**
     * Continuation-shape parser for the user-library playlist list. Mirrors
     * [parseUserPlaylists] but reads from `continuationContents.musicShelfContinuation`.
     */
    private fun parseUserPlaylistsContinuationPage(response: JsonObject): List<YTMusicPlaylist> {
        val out = mutableListOf<YTMusicPlaylist>()

        fun collect(items: JsonArray?) {
            for (item in items ?: return) {
                val renderer = item.asObject()
                    ?.get("musicTwoRowItemRenderer")?.asObject()
                    ?: item.asObject()?.get("musicResponsiveListItemRenderer")?.asObject()
                    ?: continue  // skips the trailing continuationItemRenderer
                parseSinglePlaylistFromTwoRowRenderer(renderer)?.let { out.add(it) }
            }
        }

        // Legacy shelf envelope.
        collect(
            response.navigatePath("continuationContents", "musicShelfContinuation", "contents")?.asArray()
        )
        // Grid envelope — FEmusic_liked_playlists renders as a gridRenderer on
        // the web client, same as FEmusic_liked_albums.
        collect(
            response.navigatePath("continuationContents", "gridContinuation", "items")?.asArray()
        )
        // Current envelope — both shelf and grid continuations can arrive as
        // an append action instead of a continuationContents block.
        response["onResponseReceivedActions"]?.asArray()?.forEach { action ->
            collect(
                action.asObject()
                    ?.navigatePath("appendContinuationItemsAction", "continuationItems")
                    ?.asArray()
            )
        }
        return out
    }

    /**
     * Parses a single playlist entry from a `musicTwoRowItemRenderer` (or
     * `musicResponsiveListItemRenderer`) object. Shared by [parseUserPlaylists]
     * and [parseUserPlaylistsContinuationPage].
     *
     * Returns `null` if the renderer does not represent an accepted user playlist
     * (e.g. missing browseId, non-VL prefix, built-in pseudo-playlists, or no title).
     */
    private fun parseSinglePlaylistFromTwoRowRenderer(renderer: JsonObject): YTMusicPlaylist? {
        val browseId = renderer.navigatePath(
            "navigationEndpoint", "browseEndpoint", "browseId",
        )?.asString() ?: return null

        // Accept only playlist browseIds (VL-prefixed). Filter
        // out built-ins and non-playlist tiles.
        if (!browseId.startsWith("VL")) return null
        if (browseId == "VLLM" || browseId == "VLSE") return null

        val playlistId = browseId.removePrefix("VL")

        val title = renderer["title"]?.asObject()
            ?.get("runs")?.asArray()
            ?.firstOrNull()?.asObject()
            ?.get("text")?.asString()
            ?: renderer["flexColumns"]?.asArray()
                ?.firstOrNull()?.asObject()
                ?.navigatePath(
                    "musicResponsiveListItemFlexColumnRenderer",
                    "text",
                    "runs",
                )?.asArray()
                ?.firstOrNull()?.asObject()
                ?.get("text")?.asString()
            ?: return null

        val thumbnailUrl = renderer.navigatePath(
            "thumbnailRenderer", "musicThumbnailRenderer",
            "thumbnail", "thumbnails",
        )?.firstArray()?.lastOrNull()
            ?.asObject()?.get("url")?.asString()

        val subtitleText = renderer["subtitle"]?.asObject()
            ?.get("runs")?.asArray()
            ?.mapNotNull { it.asObject()?.get("text")?.asString() }
            ?.joinToString("")
        val trackCount = subtitleText?.let { TRACK_COUNT_REGEX.find(it) }
            ?.groupValues?.getOrNull(1)?.toIntOrNull()

        return YTMusicPlaylist(
            playlistId = playlistId,
            title = title,
            thumbnailUrl = thumbnailUrl,
            trackCount = trackCount,
        )
    }

    // ── Utility helpers ──────────────────────────────────────────────────

    /**
     * Parses a duration string like "3:45" or "1:02:30" into milliseconds.
     *
     * @return Duration in milliseconds, or null if the format is unrecognized.
     */
    private fun parseDurationToMs(duration: String?): Long? {
        if (duration == null) return null
        val parts = duration.split(":").mapNotNull { it.toIntOrNull() }
        return when (parts.size) {
            2 -> (parts[0] * 60L + parts[1]) * 1000L
            3 -> (parts[0] * 3600L + parts[1] * 60L + parts[2]) * 1000L
            else -> null
        }
    }

    // Search-tab shelf parsers live in SearchResponseParser.kt as top-level
    // internal functions so that follow-up artist-profile parsers (Task 2)
    // can grow without pushing this file past 1000 LOC.

    private val TRACK_COUNT_REGEX = Regex("""(\d+)\s+(?:songs?|tracks?)""")

    /**
     * Extracts the continuation token from any of the four InnerTube response
     * shapes that can carry it.
     *
     * Shape 1 – `continuationContents.musicPlaylistShelfContinuation` or
     *   `musicShelfContinuation` (liked-songs page 2+):
     *   token at `.continuations[0].nextContinuationData.continuation`
     *
     * Shape 2 – `onResponseReceivedActions[*].appendContinuationItemsAction`
     *   (playlist page 2+, the shape our captured fixtures actually return):
     *   last item in `continuationItems` → `continuationItemRenderer
     *   .continuationEndpoint.continuationCommand.token`
     *
     * Shape 3 – initial twoColumn browse (`contents.twoColumnBrowseResultsRenderer`):
     *   last item in `...musicPlaylistShelfRenderer.contents` → same
     *   `continuationItemRenderer` path as Shape 2.
     *
     * Shape 4 – initial singleColumn browse (`contents.singleColumnBrowseResultsRenderer`):
     *   4a) last item in `...musicShelfRenderer.contents` → same
     *       `continuationItemRenderer` path as Shape 2.
     *   4b) `...musicShelfRenderer.continuations[0].nextContinuationData.continuation`
     *       (liked-songs / `FEmusic_liked_videos` — token lives at shelf level, not
     *       as a synthetic last item in `contents`).
     *
     * Returns the first token found across all shapes, or null if none present.
     */
    private fun extractContinuationToken(response: JsonObject): String? {
        // Shape 1: continuationContents.musicPlaylistShelfContinuation or musicShelfContinuation
        val continuationContents = response["continuationContents"]?.asObject()
        if (continuationContents != null) {
            val shelf = continuationContents["musicPlaylistShelfContinuation"]?.asObject()
                ?: continuationContents["musicShelfContinuation"]?.asObject()
            val token = shelf?.get("continuations")?.asArray()
                ?.firstOrNull()?.asObject()
                ?.navigatePath("nextContinuationData", "continuation")?.asString()
            if (token != null) return token
            // Also check last item for continuationItemRenderer (some continuation responses
            // embed the next-page token as the last item rather than a top-level continuations key).
            val lastItemToken = shelf?.get("contents")?.asArray()
                ?.lastOrNull()?.asObject()
                ?.navigatePath(
                    "continuationItemRenderer", "continuationEndpoint",
                    "continuationCommand", "token",
                )?.asString()
            if (lastItemToken != null) return lastItemToken
        }

        // Shape 2: onResponseReceivedActions[*].appendContinuationItemsAction.continuationItems
        val actions = response["onResponseReceivedActions"]?.asArray()
        if (actions != null) {
            for (action in actions) {
                val items = action.asObject()
                    ?.navigatePath("appendContinuationItemsAction", "continuationItems")
                    ?.asArray()
                    ?: continue
                val token = items.lastOrNull()?.asObject()
                    ?.navigatePath(
                        "continuationItemRenderer", "continuationEndpoint",
                        "continuationCommand", "token",
                    )?.asString()
                if (token != null) return token
            }
        }

        // Shape 3: initial twoColumn browse — last item in musicPlaylistShelfRenderer.contents
        val twoColumnShelfContents = response.navigatePath(
            "contents", "twoColumnBrowseResultsRenderer",
            "secondaryContents", "sectionListRenderer", "contents",
        )?.asArray()?.firstOrNull()?.asObject()
            ?.get("musicPlaylistShelfRenderer")?.asObject()
            ?.get("contents")?.asArray()
        if (twoColumnShelfContents != null) {
            val token = twoColumnShelfContents.lastOrNull()?.asObject()
                ?.navigatePath(
                    "continuationItemRenderer", "continuationEndpoint",
                    "continuationCommand", "token",
                )?.asString()
            if (token != null) return token
        }

        // Shape 4: initial singleColumn browse — two sub-shapes:
        //   4a) last item in musicShelfRenderer.contents → continuationItemRenderer
        //   4b) musicShelfRenderer.continuations[0].nextContinuationData.continuation
        //       (used by FEmusic_liked_videos; the token sits at the shelf level, not as
        //        a synthetic last item in contents)
        val singleColumnSections = response.navigatePath(
            "contents", "singleColumnBrowseResultsRenderer", "tabs",
        )?.firstArray()?.firstOrNull()?.asObject()
            ?.navigatePath("tabRenderer", "content", "sectionListRenderer", "contents")
            ?.asArray()
        if (singleColumnSections != null) {
            for (section in singleColumnSections) {
                val shelf = section.asObject()?.get("musicShelfRenderer")?.asObject() ?: continue
                // 4a: last content item may be a continuationItemRenderer
                val contItemToken = shelf["contents"]?.asArray()
                    ?.lastOrNull()?.asObject()
                    ?.navigatePath(
                        "continuationItemRenderer", "continuationEndpoint",
                        "continuationCommand", "token",
                    )?.asString()
                if (contItemToken != null) return contItemToken
                // 4b: liked-songs / singleColumn shelf-level continuations array
                val shelfContToken = shelf["continuations"]?.asArray()
                    ?.firstOrNull()?.asObject()
                    ?.navigatePath("nextContinuationData", "continuation")?.asString()
                if (shelfContToken != null) return shelfContToken
            }
        }

        // Shape 5a: continuationContents.gridContinuation (Library Albums /
        // Playlists page 2+). Grid continuations carry the token either at
        // shelf level or as a trailing synthetic item, same as the shelf shapes.
        continuationContents?.get("gridContinuation")?.asObject()?.let { grid ->
            grid["continuations"]?.asArray()
                ?.firstOrNull()?.asObject()
                ?.navigatePath("nextContinuationData", "continuation")?.asString()
                ?.let { return it }
            grid["items"]?.asArray()
                ?.lastOrNull()?.asObject()
                ?.navigatePath(
                    "continuationItemRenderer", "continuationEndpoint",
                    "continuationCommand", "token",
                )?.asString()
                ?.let { return it }
        }

        // Shape 5b: initial singleColumn browse whose section is a gridRenderer
        // (FEmusic_liked_albums, and FEmusic_liked_playlists on the web client).
        // Both wrappings parseSavedAlbums already walks are handled: a bare
        // gridRenderer and one nested inside itemSectionRenderer.contents[0].
        if (singleColumnSections != null) {
            for (section in singleColumnSections) {
                val sectionObj = section.asObject() ?: continue
                val grid = sectionObj["gridRenderer"]?.asObject()
                    ?: sectionObj["itemSectionRenderer"]?.asObject()
                        ?.get("contents")?.asArray()
                        ?.firstOrNull()?.asObject()
                        ?.get("gridRenderer")?.asObject()
                    ?: continue
                grid["items"]?.asArray()
                    ?.lastOrNull()?.asObject()
                    ?.navigatePath(
                        "continuationItemRenderer", "continuationEndpoint",
                        "continuationCommand", "token",
                    )?.asString()
                    ?.let { return it }
                grid["continuations"]?.asArray()
                    ?.firstOrNull()?.asObject()
                    ?.navigatePath("nextContinuationData", "continuation")?.asString()
                    ?.let { return it }
            }
        }

        return null
    }

    /** Test seam — allows unit tests to call [extractContinuationToken] without reflection. */
    internal fun extractContinuationTokenForTest(response: JsonObject): String? =
        extractContinuationToken(response)

    /**
     * Parses tracks from a continuation-response shape. Handles two envelopes:
     *
     *   1) continuationContents.{musicPlaylistShelfContinuation | musicShelfContinuation}
     *      .contents[*].musicResponsiveListItemRenderer (used by liked-songs
     *      continuation responses).
     *
     *   2) onResponseReceivedActions[*].appendContinuationItemsAction
     *      .continuationItems[*].musicResponsiveListItemRenderer (used by
     *      twoColumn playlist continuation responses; the trailing
     *      continuationItemRenderer is skipped).
     *
     * Each item is the same musicResponsiveListItemRenderer that
     * [parseTrackFromRenderer] already understands.
     */
    private fun parseContinuationPage(response: JsonObject): List<YTMusicTrack> {
        val out = mutableListOf<YTMusicTrack>()

        // Shape 1: continuationContents.{musicPlaylistShelfContinuation | musicShelfContinuation}
        val cc = response["continuationContents"]?.asObject()
        if (cc != null) {
            val shelf = cc["musicPlaylistShelfContinuation"]?.asObject()
                ?: cc["musicShelfContinuation"]?.asObject()
            val items = shelf?.get("contents")?.asArray()
            if (items != null) {
                for (item in items) {
                    val renderer = item.asObject()
                        ?.get("musicResponsiveListItemRenderer")?.asObject()
                        ?: continue
                    parseTrackFromRenderer(renderer)?.let { out.add(it) }
                }
            }
        }

        // Shape 2: onResponseReceivedActions[*].appendContinuationItemsAction.continuationItems
        val actions = response["onResponseReceivedActions"]?.asArray()
        if (actions != null) {
            for (action in actions) {
                val items = action.asObject()
                    ?.get("appendContinuationItemsAction")?.asObject()
                    ?.get("continuationItems")?.asArray()
                    ?: continue
                for (item in items) {
                    val renderer = item.asObject()
                        ?.get("musicResponsiveListItemRenderer")?.asObject()
                        ?: continue  // skips continuationItemRenderer entries
                    parseTrackFromRenderer(renderer)?.let { out.add(it) }
                }
            }
        }

        return out
    }

    /** Test seam — allows unit tests to call [parseContinuationPage] without reflection. */
    internal fun parseContinuationPageForTest(response: JsonObject): List<YTMusicTrack> =
        parseContinuationPage(response)

    private val expectedCountRegex = Regex("""([\d,]+)\s+(?:songs?|tracks?|videos?)""", RegexOption.IGNORE_CASE)

    /**
     * Reads the playlist's reported track count from the response header. Used
     * by [paginateBrowse] callers to verify that pagination didn't silently
     * stop short.
     *
     * Walks two known header shapes (modern editable header, legacy detail
     * header), concatenates the secondSubtitle runs, and matches the first
     * "X songs" / "X tracks" / "X videos" pattern. Comma thousands separators
     * are stripped.
     *
     * Returns null when the header is absent (Liked Songs, library list, Home
     * Mixes) or the count can't be parsed.
     */
    private fun extractExpectedTrackCount(response: JsonObject): Int? {
        val runs = response.navigatePath(
            "header", "musicEditablePlaylistDetailHeaderRenderer", "header",
            "musicResponsiveHeaderRenderer", "secondSubtitle", "runs",
        )?.asArray()
            ?: response.navigatePath(
                "header", "musicDetailHeaderRenderer", "secondSubtitle", "runs",
            )?.asArray()
            ?: return null

        val text = runs.joinToString(separator = "") {
            it.asObject()?.get("text")?.asString() ?: ""
        }
        val match = expectedCountRegex.find(text) ?: return null
        return match.groupValues[1].replace(",", "").toIntOrNull()
    }

    internal fun extractExpectedTrackCountForTest(response: JsonObject): Int? =
        extractExpectedTrackCount(response)

    // ── Pagination ───────────────────────────────────────────────────────

    /**
     * Result of a paginated browse walk.
     *
     * @property items         Accumulated parsed items from all successful pages.
     * @property pagesFetched  Including the initial page (always >= 1).
     * @property partial       True if a continuation page failed after retries OR
     *                         the safety cap was hit.
     * @property partialReason Human-readable explanation when partial.
     */
    internal data class PaginationResult<T>(
        val items: List<T>,
        val pagesFetched: Int,
        val partial: Boolean,
        val partialReason: String?,
    )

    /**
     * Walks an InnerTube browse response's continuation chain, accumulating
     * items via [parsePage].
     *
     * Retry policy:
     *   - Transient failure (null body, HTTP 5xx, network error): retry up to
     *     2 times with [RETRY_BACKOFFS_MS] backoff, then mark partial.
     *   - Permanent failure (HTTP 4xx, esp. 401/403): no retry, mark partial.
     *   - [MAX_PAGES] reached with token still pending: stop, mark partial.
     *
     * The [parsePage] lambda is called once per page (initial + continuations).
     */
    private suspend fun <T> paginateBrowse(
        initialResponse: JsonObject,
        maxPages: Int = MAX_PAGES,
        parsePage: (JsonObject) -> List<T>,
    ): PaginationResult<T> {
        val items = mutableListOf<T>()
        items += parsePage(initialResponse)
        var token = extractContinuationToken(initialResponse)
        var pages = 1
        var partial = false
        var partialReason: String? = null

        while (token != null && pages < maxPages) {
            val (next, attempts) = browseWithRetry(token)
            if (next == null) {
                partial = true
                partialReason = "page ${pages + 1} failed after $attempts attempts"
                Log.w(TAG, "paginateBrowse: $partialReason")
                break
            }
            items += parsePage(next)
            token = extractContinuationToken(next)
            pages++
        }

        // Hitting the caller-supplied cap with a token still pending is only
        // partial when the cap is the safety MAX_PAGES. A caller-imposed cap
        // (e.g. home-mix radio capped at 1 page) is "as much as we wanted",
        // not a partial fetch.
        if (token != null && pages >= maxPages && maxPages == MAX_PAGES) {
            partial = true
            partialReason = "hit MAX_PAGES=$MAX_PAGES safety cap"
            Log.w(TAG, "paginateBrowse: $partialReason")
        }

        return PaginationResult(items, pages, partial, partialReason)
    }

    /**
     * Calls [InnerTubeClient.browseWithStatus] with retry-on-transient policy.
     * Returns (body or null, total attempt count). On 4xx, does not retry.
     */
    private suspend fun browseWithRetry(token: String): Pair<JsonObject?, Int> {
        var attempts = 0
        var outcome = innerTubeClient.browseWithStatus(token)
        attempts++
        if (outcome.body != null) return outcome.body to attempts
        if (outcome.statusCode in 400..499) return null to attempts  // permanent

        for (backoff in RETRY_BACKOFFS_MS) {
            kotlinx.coroutines.delay(backoff)
            outcome = innerTubeClient.browseWithStatus(token)
            attempts++
            if (outcome.body != null) return outcome.body to attempts
            if (outcome.statusCode in 400..499) return null to attempts  // permanent
        }
        return null to attempts
    }

    /** Test seam — allows unit tests to call [paginateBrowse] without reflection. */
    internal suspend fun <T> paginateBrowseForTest(
        initialResponse: JsonObject,
        maxPages: Int = MAX_PAGES,
        parsePage: (JsonObject) -> List<T>,
    ): PaginationResult<T> = paginateBrowse(initialResponse, maxPages, parsePage)
}

// ── JsonElement navigation extensions ────────────────────────────────────────
// Exposed as `internal` so SearchResponseParser.kt (and future parser files in
// this module) can reuse them without duplication.

/**
 * Safely navigates a chain of JSON object keys.
 *
 * Returns the [JsonElement] at the end of the path, or null if any key is missing
 * or the intermediate value is not a [JsonObject].
 */
internal fun JsonObject.navigatePath(vararg keys: String): JsonElement? {
    var current: JsonElement = this
    for (key in keys) {
        current = (current as? JsonObject)?.get(key) ?: return null
    }
    return current
}

/** Safely casts to [JsonObject], returning null on type mismatch. */
internal fun JsonElement.asObject(): JsonObject? = this as? JsonObject

/** Safely casts to [JsonArray], returning null on type mismatch. */
internal fun JsonElement.asArray(): JsonArray? = this as? JsonArray

/**
 * If this element is a [JsonArray], returns it; otherwise returns null.
 * Useful when the navigation target might already be an array.
 */
internal fun JsonElement.firstArray(): JsonArray? = this as? JsonArray

/** Safely extracts a string primitive value, returning null on type mismatch. */
internal fun JsonElement.asString(): String? =
    try { jsonPrimitive.contentOrNull } catch (_: Exception) { null }
