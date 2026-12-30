package com.stash.core.data.link

import android.util.Log
import com.stash.core.data.album.SavedAlbum
import com.stash.core.data.album.SavedAlbums
import com.stash.core.data.album.toSavedAlbum
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.listenbrainz.ListenBrainzPlaylistClient
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.weblibrary.ImportSelection
import com.stash.core.data.weblibrary.ImportedPlaylist
import com.stash.core.data.weblibrary.WebLibraryContent
import com.stash.core.data.weblibrary.WebLibraryFile
import com.stash.core.data.weblibrary.WebLibraryImporter
import com.stash.core.data.weblink.handoff.WireSong
import com.stash.core.model.SyncResult
import com.stash.data.spotify.SpotifyLibrary
import com.stash.data.spotify.SpotifyEmbedClient
import com.stash.data.spotify.SpotifyEmbedEntity
import com.stash.data.spotify.model.SpotifyTrackItem
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.model.TrackSummary
import com.stash.data.ytmusic.model.YTMusicTrack
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** What a link brings in. */
enum class LinkKind { PLAYLIST, ALBUM, SONG }

/** A pasted link, read: what it is, its songs, and the playlist it becomes ([sourceId]). */
data class LinkPreview(
    val kind: LinkKind,
    val name: String,
    /** Who made the playlist, the album's artist, the song's artist. */
    val byline: String?,
    val coverUrl: String?,
    /** "Spotify", "YouTube Music", "Deezer" or "SoundCloud"; empty for a file ([fromFile]). */
    val service: String,
    val songs: List<WireSong>,
    /** The playlist it becomes (an album's is the one saving it from its album page makes, so the page shows it saved). */
    val sourceId: String,
    /** Only the first songs could be read: a long Spotify playlist without a Spotify login (its embed page lists 100). */
    val partial: Boolean = false,
    /** A song link opened from a playlist or album: that list, to offer instead. */
    val fromList: MusicLink? = null,
    val soundCloudSongs: List<SoundCloudLinkSong>? = null,
    /**
     * A playlist file the listener picked ("+" › Import a playlist file, [com.stash.core.data.playlistfile.PlaylistFileImport]),
     * not a link: no service and no cover, and the screen says where it is from.
     */
    val fromFile: Boolean = false,
)

sealed interface LinkLoad {
    data class Ok(val preview: LinkPreview) : LinkLoad
    data class Failed(val message: String) : LinkLoad
}

/** What adding a link did: the playlist it is in, and the songs it gained. */
data class LinkAdded(val playlistId: Long, val songsAdded: Int)

/**
 * Paste links (release plan item: "Paste playlist links Spotify or YouTube. Playlists, albums, or tracks to add to library and
 * download"): reads a [MusicLink] into a [LinkPreview], then brings it into the library once, as it is now (a snapshot; a
 * playlist pasted again gains the songs it lacks). Songs go through the web library's importer ([WebLibraryImporter]: matched
 * by identity to a song already here, else a new stream-only row; songs this phone blocked are left out; nothing is removed).
 *
 * - A playlist becomes a playlist of the listener's own (`custom_link_spotify_<id>`, `custom_link_yt_<id>`, `custom_link_dz_<id>`).
 * - An album becomes the playlist its album page's Save makes (`album:youtube:<MPREb_…>`), or `album:spotify:<id>`, `album:deezer:<id>`.
 * - A song goes into one playlist of songs from links ([SONGS_SOURCE_ID]).
 * - A playlist file ("+" › Import a playlist file) is read into a preview elsewhere
 *   ([com.stash.core.data.playlistfile.PlaylistFileImport], `custom_link_file_<its name's hash>`) and added here like a link's.
 *
 * Nothing needs a login: Spotify's embed pages, YouTube Music's own pages and Deezer's open catalog are read anonymously. A Spotify playlist
 * longer than its embed page's 100 songs comes whole only through [SpotifyLibrary.getPlaylistTracks] (a Spotify login, or
 * the Web API when it isn't rate-limited); otherwise its first 100, and the preview says so.
 */
@Singleton
class LinkImporter @Inject constructor(
    private val spotifyEmbed: SpotifyEmbedClient,
    private val spotifyApi: SpotifyLibrary,
    private val youtube: YTMusicApiClient,
    private val importer: WebLibraryImporter,
    private val playlists: PlaylistDao,
    private val musicRepository: MusicRepository,
    private val soundCloud: SoundCloudLinkImport? = null,
    private val listenBrainz: ListenBrainzPlaylistClient? = null,
    private val deezer: DeezerLinkClient? = null,
) {

    /** Reads [link]; never throws but a cancellation. */
    suspend fun load(link: MusicLink): LinkLoad = try {
        when (link) {
            is MusicLink.SoundCloud -> soundCloud?.load(link.url) ?: LinkLoad.Failed(CANT_OPEN)
            // Albums and songs open on the album page before they get here (the app's navigation); this is a stray one.
            is MusicLink.TidalAlbum, is MusicLink.TidalTrack -> LinkLoad.Failed(TIDAL_OPEN_ALBUM)
            is MusicLink.TidalUnsupported -> LinkLoad.Failed(tidalUnsupported(link.kind))
            is MusicLink.SpotifyShort -> {
                val target = spotifyEmbed.resolveShortLink(link.url)?.let(MusicLinks::parse)
                if (target == null || target is MusicLink.SpotifyShort) LinkLoad.Failed(NOT_MUSIC) else load(target)
            }
            is MusicLink.SpotifyPlaylist -> spotifyPlaylist(link.id)
            is MusicLink.SpotifyAlbum -> spotifyEmbed.get("album", link.id)?.let { e ->
                ok(LinkPreview(LinkKind.ALBUM, e.name, e.subtitle, e.coverUrl, SPOTIFY, e.songs(), "album:spotify:${link.id}"))
            } ?: LinkLoad.Failed(CANT_OPEN)
            is MusicLink.SpotifyTrack -> spotifyEmbed.get("track", link.id)?.let { e ->
                ok(LinkPreview(LinkKind.SONG, e.name, e.tracks.firstOrNull()?.artist, e.coverUrl, SPOTIFY, e.songs(cover = e.coverUrl), SONGS_SOURCE_ID))
            } ?: LinkLoad.Failed(CANT_OPEN)
            is MusicLink.YouTubePlaylist -> youtubePlaylist(link.id)
            is MusicLink.ListenBrainzPlaylist -> listenBrainzPlaylist(link.mbid)
            is MusicLink.DeezerShort -> deezer?.resolveShortLink(link.url)?.let { load(it) } ?: LinkLoad.Failed(NOT_MUSIC)
            is MusicLink.DeezerPlaylist -> deezer(LinkKind.PLAYLIST, deezerPlaylistSourceId(link.id)) { it.playlist(link.id) }
            is MusicLink.DeezerAlbum -> deezer(LinkKind.ALBUM, SavedAlbums.sourceId("deezer", link.id)) { it.album(link.id) }
            is MusicLink.DeezerTrack -> deezer(LinkKind.SONG, SONGS_SOURCE_ID) { it.track(link.id) }
            is MusicLink.YouTubeAlbum -> youtubeAlbum(link.browseId)
            is MusicLink.YouTubeSong -> youtube.getSong(link.videoId)?.let { s ->
                val song = WireSong(
                    title = s.title, artist = s.artist, album = s.album, durationMs = s.durationMs,
                    refs = mapOf(WebLibraryFile.YOUTUBE_SOURCE to s.videoId), artwork = listOfNotNull(s.thumbnailUrl),
                )
                LinkLoad.Ok(
                    LinkPreview(
                        LinkKind.SONG, s.title, s.artist, s.thumbnailUrl, YOUTUBE, listOf(song), SONGS_SOURCE_ID,
                        fromList = link.listId?.let { MusicLink.YouTubePlaylist(it) },
                    ),
                )
            } ?: LinkLoad.Failed(CANT_OPEN)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "load failed: ${e.javaClass.simpleName}")
        LinkLoad.Failed(CANT_OPEN)
    }

    /**
     * The playlist [preview] became already, or null. An album is also found saved any other way
     * ([SavedAlbums.findSaved]): YouTube Music's synced copy (`MPREb_…`), its page's Save, or another
     * service's link for the same title, artist and songs.
     */
    suspend fun existing(preview: LinkPreview): Long? =
        playlists.findBySourceId(preview.sourceId)?.takeIf { it.isActive }?.id
            ?: if (preview.kind == LinkKind.ALBUM) savedCopyOf(preview)?.playlistId else null

    /** The album [preview] is, saved already under another key, or null. */
    private suspend fun savedCopyOf(preview: LinkPreview): SavedAlbum? {
        val saved = playlists.observeSavedAlbums().first()
        return withContext(Dispatchers.Default) {
            SavedAlbums.findSaved(
                saved = saved.map { it.toSavedAlbum() },
                sourceIds = listOf(preview.sourceId),
                title = preview.name,
                artist = preview.byline.orEmpty(),
                songTitles = preview.songs.map { it.title },
            )
        }
    }

    /**
     * Brings [preview] into the library, its playlist kept on the phone when [download]; [progress] is told the songs matched
     * so far of all. Safe to run again: the playlist gains only what it lacks.
     */
    suspend fun add(preview: LinkPreview, download: Boolean, progress: (done: Int, total: Int) -> Unit): LinkAdded {
        if (preview.soundCloudSongs != null) return requireNotNull(soundCloud).add(preview, download, progress)
        // An album taken out under this key (Remove hides a pasted Spotify album, so the Spotify sync
        // can't bring it back), or one the sync hid: saving it again brings that row back, as the
        // listener's own save, which the sync never reads, rewrites or hides.
        if (preview.kind == LinkKind.ALBUM) {
            playlists.findBySourceId(preview.sourceId)?.takeIf { !it.isActive }?.let { removed ->
                playlists.setUserHidden(removed.id, false)
                playlists.takeIntoStash(removed.id)
                // Its removal note (or an old sync stamp) goes: it's saved here again.
                playlists.forgetMirrorStamp(removed.id)
            }
        }
        // An album saved already another way is that album: never a second copy, or a second download.
        if (preview.kind == LinkKind.ALBUM && playlists.findBySourceId(preview.sourceId)?.isActive != true) {
            savedCopyOf(preview)?.let { saved ->
                if (download) musicRepository.setPlaylistDownload(saved.playlistId, true)
                return LinkAdded(saved.playlistId, 0)
            }
        }
        val now = System.currentTimeMillis()
        val content = WebLibraryContent(
            likes = emptyList(),
            playlists = listOf(ImportedPlaylist(preview.sourceId, nameOf(preview), preview.songs, now, now)),
            history = emptyList(),
        )
        val result = importer.import(content, ImportSelection(likes = false, plays = false), ORIGIN, { it.id }, progress)
        val playlist = playlists.findBySourceId(preview.sourceId) ?: error("the playlist wasn't made")
        // Its cover: a song's isn't the playlist of songs from links' (that one shows its songs' covers).
        if (preview.kind != LinkKind.SONG && playlist.artUrl.isNullOrEmpty() && preview.coverUrl != null) {
            playlists.updateArtUrl(playlist.id, preview.coverUrl)
        }
        if (download) musicRepository.setPlaylistDownload(playlist.id, true)
        return LinkAdded(playlist.id, result.songsAdded)
    }

    private fun nameOf(preview: LinkPreview) = if (preview.kind == LinkKind.SONG) SONGS_NAME else preview.name.take(MAX_NAME)

    private suspend fun spotifyPlaylist(id: String): LinkLoad {
        val embed = spotifyEmbed.get("playlist", id)
        // The whole playlist when Spotify gives it (a login, or the Web API); else the embed page's first 100.
        val whole = if (embed == null || embed.tracks.size >= SpotifyEmbedClient.EMBED_CAP) wholeSpotifyPlaylist(id) else null
        if (embed == null && whole == null) return LinkLoad.Failed(CANT_OPEN_PLAYLIST)
        val songs = whole?.takeIf { it.size >= (embed?.tracks?.size ?: 0) } ?: embed!!.songs()
        return ok(
            LinkPreview(
                kind = LinkKind.PLAYLIST,
                name = embed?.name ?: "Spotify playlist",
                byline = embed?.subtitle,
                coverUrl = embed?.coverUrl,
                service = SPOTIFY,
                songs = songs,
                sourceId = "${PLAYLIST_PREFIX}spotify_$id",
                partial = songs.size == embed?.tracks?.size && embed.tracks.size >= SpotifyEmbedClient.EMBED_CAP,
            ),
        )
    }

    private suspend fun wholeSpotifyPlaylist(id: String): List<WireSong>? = try {
        (spotifyApi.getPlaylistTracks(id) as? SyncResult.Success)?.data?.tracks?.mapNotNull { it.wire() }?.takeIf { it.isNotEmpty() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Rate-limited, or no login for GraphQL: the embed page's songs stand.
        Log.d(TAG, "whole playlist unavailable: ${e.javaClass.simpleName}")
        null
    }

    private suspend fun youtubePlaylist(id: String): LinkLoad {
        // An album's own playlist is that album.
        if (id.startsWith(ALBUM_PLAYLIST_PREFIX)) youtube.albumOfPlaylist(id)?.let { return youtubeAlbum(it) }
        val header = youtube.getPlaylistHeader(id)
        val tracks = when (val r = youtube.getPlaylistTracks(id)) {
            is SyncResult.Success -> r.data
            else -> return LinkLoad.Failed(CANT_OPEN_PLAYLIST)
        }
        return ok(
            LinkPreview(
                kind = LinkKind.PLAYLIST,
                name = header?.title ?: "YouTube Music playlist",
                byline = header?.author,
                coverUrl = header?.thumbnailUrl,
                service = YOUTUBE,
                songs = tracks.tracks.map { it.wire() },
                sourceId = youTubePlaylistSourceId(id),
                partial = tracks.partial,
            ),
        )
    }

    /**
     * A ListenBrainz playlist (issue #1113): Weekly Jams and Weekly Exploration from the ListenBrainz card, or any playlist's
     * pasted link. Its songs have words only (title, artist, album), so they are matched as a playlist file's are. Each week's
     * Weekly Jams is a new playlist on ListenBrainz with its own MBID, so each becomes its own playlist here, named as
     * ListenBrainz names it ("Weekly Jams for rob, week of 2026-12-14 Mon"): last week's stays as it was.
     */
    private suspend fun listenBrainzPlaylist(mbid: String): LinkLoad {
        val client = listenBrainz ?: return LinkLoad.Failed(CANT_OPEN)
        return when (val r = client.playlist(mbid)) {
            is ListenBrainzPlaylistClient.Fetch.Ok -> ok(
                LinkPreview(
                    kind = LinkKind.PLAYLIST,
                    name = r.value.title,
                    byline = r.value.creator,
                    coverUrl = null,
                    service = LISTENBRAINZ,
                    songs = r.value.songs,
                    sourceId = listenBrainzSourceId(r.value.mbid),
                ),
            )
            ListenBrainzPlaylistClient.Fetch.NotFound -> LinkLoad.Failed(CANT_OPEN_PLAYLIST)
            ListenBrainzPlaylistClient.Fetch.Unavailable -> LinkLoad.Failed(CANT_OPEN)
        }
    }

    /** A public Deezer playlist, album or song. Its songs come with their ISRCs, so they are matched as the exact recordings. */
    private suspend fun deezer(
        kind: LinkKind,
        sourceId: String,
        read: suspend (DeezerLinkClient) -> DeezerLinkClient.Fetch<DeezerList>,
    ): LinkLoad {
        val client = deezer ?: return LinkLoad.Failed(CANT_OPEN)
        return when (val r = read(client)) {
            is DeezerLinkClient.Fetch.Ok -> ok(
                LinkPreview(kind, r.value.title, r.value.byline, r.value.coverUrl, DEEZER, r.value.songs, sourceId, partial = r.value.partial),
            )
            DeezerLinkClient.Fetch.NotFound -> LinkLoad.Failed(if (kind == LinkKind.PLAYLIST) CANT_OPEN_PLAYLIST else CANT_OPEN)
            DeezerLinkClient.Fetch.Unavailable -> LinkLoad.Failed(CANT_OPEN)
        }
    }

    private suspend fun youtubeAlbum(browseId: String): LinkLoad {
        val album = youtube.getAlbum(browseId)
        if (album.title.isBlank()) return LinkLoad.Failed(CANT_OPEN)
        return ok(
            LinkPreview(
                kind = LinkKind.ALBUM,
                name = album.title,
                byline = album.artist.takeIf { it.isNotBlank() },
                coverUrl = album.thumbnailUrl,
                service = YOUTUBE,
                songs = album.tracks.map { it.wire(album.title, album.thumbnailUrl) },
                // The id its album page saves it under (AlbumDiscoveryViewModel `savedSourceId`): the page then shows it saved.
                sourceId = "album:youtube:$browseId",
            ),
        )
    }

    /** A link with no songs (an empty playlist, a page of podcasts) is nothing to add. */
    private fun ok(preview: LinkPreview): LinkLoad =
        if (preview.songs.isEmpty()) LinkLoad.Failed(NO_SONGS) else LinkLoad.Ok(preview)

    companion object {
        private const val TAG = "LinkImporter"

        /** Plays and likes never come from a link; the import still names where it came from. */
        private const val ORIGIN = "link"

        private const val SPOTIFY = "Spotify"
        private const val YOUTUBE = "YouTube Music"
        const val LISTENBRAINZ = "ListenBrainz"
        const val DEEZER = "Deezer"

        /** A playlist from a link: CUSTOM, shown by Library like every `custom_%` playlist. */
        const val PLAYLIST_PREFIX = "custom_link_"

        /**
         * The library playlist that keeps YouTube Music playlist [playlistId] (with or without its `VL` browse
         * prefix): one key whether it came from a pasted link or the album page (Home's Moods & moments), so
         * saving it twice files it once.
         */
        fun youTubePlaylistSourceId(playlistId: String): String = "${PLAYLIST_PREFIX}yt_${playlistId.removePrefix("VL")}"

        /** The library playlist that keeps ListenBrainz playlist [mbid]. */
        fun listenBrainzSourceId(mbid: String): String = "${PLAYLIST_PREFIX}lb_${mbid.lowercase()}"

        /** The library playlist that keeps Deezer playlist [id]. */
        fun deezerPlaylistSourceId(id: String): String = "${PLAYLIST_PREFIX}dz_$id"

        /** The playlist songs pasted one at a time go into. */
        const val SONGS_SOURCE_ID = "custom_link_songs"
        const val SONGS_NAME = "Songs from links"

        private const val ALBUM_PLAYLIST_PREFIX = "OLAK5uy_"
        private const val MAX_NAME = 100

        /** A Tidal link of a kind the app cannot open yet ([MusicLink.TidalUnsupported.kind]: playlist, artist, mix, video). */
        fun tidalUnsupported(kind: String) = "Tidal $kind links aren't supported yet."

        const val TIDAL_OPEN_ALBUM = "Open Tidal album links from Search, or share them to Stash."
        const val NOT_MUSIC = "That link isn't a playlist, an album or a song."
        const val CANT_OPEN = "Couldn't open this link. Check your connection and try again."
        const val CANT_OPEN_PLAYLIST = "Couldn't open this playlist. It may be private."
        const val NO_SONGS = "There are no songs here to add."

        private fun SpotifyEmbedEntity.songs(cover: String? = null): List<WireSong> = tracks.map { t ->
            WireSong(
                title = t.title, artist = t.artist,
                album = if (type == "album") name else null,
                durationMs = t.durationMs, spotifyId = t.id,
                artwork = listOfNotNull(cover ?: coverUrl.takeIf { type == "album" }),
            )
        }

        private fun SpotifyTrackItem.wire(): WireSong? {
            val t = track ?: return null
            if (t.id.isBlank() || t.name.isBlank()) return null
            val artist = t.artists.joinToString(", ") { it.name }.takeIf { it.isNotBlank() } ?: return null
            return WireSong(
                title = t.name, artist = artist, album = t.album?.name, durationMs = t.duration_ms.takeIf { it > 0 },
                isrc = t.isrc, spotifyId = t.id,
            )
        }

        private fun YTMusicTrack.wire() = WireSong(
            title = title, artist = artists, album = album, durationMs = durationMs,
            refs = mapOf(WebLibraryFile.YOUTUBE_SOURCE to videoId), artwork = listOfNotNull(thumbnailUrl),
        )

        private fun TrackSummary.wire(album: String, cover: String?) = WireSong(
            title = title, artist = artist, album = this.album ?: album,
            durationMs = (durationSeconds * 1000).toLong().takeIf { it > 0 },
            refs = mapOf(WebLibraryFile.YOUTUBE_SOURCE to videoId), artwork = listOfNotNull(thumbnailUrl ?: cover),
        )
    }
}
