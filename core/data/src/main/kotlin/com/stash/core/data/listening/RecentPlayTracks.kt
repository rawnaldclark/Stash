package com.stash.core.data.listening

import android.util.Log
import com.stash.core.auth.TokenManager
import com.stash.core.data.cache.AlbumCache
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.mapper.toDomain
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.sync.SoundCloudPlaylistIds
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaybackSource
import com.stash.core.model.PlaylistType
import com.stash.core.model.SCANNED_UNKNOWN_ARTIST
import com.stash.core.model.Track
import com.stash.data.ytmusic.model.AlbumDetail
import com.stash.data.ytmusic.model.AlbumSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/**
 * What a "Your listening" card plays from its start ([RecentPlay]): the album, the playlist or the Liked list as
 * its own page lists it now, so the queue is that page's. A song card's song is just the song.
 */
class RecentPlayTracks @Inject constructor(
    private val musicRepository: MusicRepository,
    private val playlistDao: PlaylistDao,
    private val albumCache: AlbumCache,
    private val tokenManager: TokenManager,
) {

    /**
     * [play]'s songs in its order; empty when none is left (a playlist deleted since, an album whose songs are
     * gone). [online]: a streamed album is loaded from its catalog only with a connection; offline, and when the
     * catalog can't load it, it is the library's songs of that album, which Download mode narrows to the ones
     * on the phone.
     */
    suspend fun tracksFor(play: RecentPlay, online: Boolean): List<Track> = when (play) {
        is RecentPlay.Song -> listOf(play.track.toDomain())
        is RecentPlay.Album -> albumTracks(play, online)
        is RecentPlay.Playlist -> musicRepository.getShownTracksByPlaylist(play.playlistId).first()
        is RecentPlay.Liked -> likedTracks()
    }

    /**
     * A saved album's page ([PlaybackSource.savedAlbumId]), a streamed album's or playlist's
     * ([PlaybackSource.streamedAlbumId]), and otherwise (or when that finds nothing) the songs the library files
     * under the album's name and artist. Never for a streamed playlist: no album is filed under its name.
     */
    private suspend fun albumTracks(album: RecentPlay.Album, online: Boolean): List<Track> {
        val id = album.albumId
        val catalog = id?.substringBefore(':', missingDelimiterValue = "").orEmpty()
        val key = id?.substringAfter(':', missingDelimiterValue = "").orEmpty()
        val found = when {
            key.isEmpty() -> emptyList()
            catalog == PlaybackSource.SAVED_ALBUM -> key.toLongOrNull()?.let { savedAlbum(it) }.orEmpty()
            online -> streamedAlbum(catalog, key)
            else -> emptyList()
        }
        if (found.isNotEmpty() || album.streamedPlaylist) return found
        return musicRepository.getTracksByAlbum(album.name, album.artist).first()
    }

    /** A saved album still in the library: its page's songs. Removed (deleted or hidden), nothing. */
    private suspend fun savedAlbum(playlistId: Long): List<Track> {
        val row = playlistDao.getById(playlistId) ?: return emptyList()
        if (!row.isActive || row.userHidden) return emptyList()
        return musicRepository.getShownTracksByPlaylist(playlistId).first()
    }

    /**
     * An album or a playlist streamed from its page, loaded again as the page loads it ([AlbumCache]) and queued as
     * the page queues it (AlbumDiscoveryViewModel.synthesizeDomainTracks, buildQueueTracks): a YouTube Music page's
     * songs by their video ids, a playlist's with each song's own artist and album; a Qobuz page's kept in the
     * library first (they have no video id). Nothing when the catalog didn't answer.
     */
    private suspend fun streamedAlbum(catalog: String, browseId: String): List<Track> {
        val source = AlbumSource.entries.firstOrNull { it.name == catalog } ?: return emptyList()
        val detail = try {
            albumCache.get(browseId, source)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "album $catalog:$browseId didn't load: ${e.message}")
            return emptyList()
        }
        return when (source) {
            AlbumSource.QOBUZ, AlbumSource.QOBUZ_PLAYLIST ->
                qobuzTracks(detail).map { it.copy(id = musicRepository.ensureTrackPersisted(it)) }
            AlbumSource.TIDAL ->
                tidalTracks(detail).map { it.copy(id = musicRepository.ensureTrackPersisted(it)) }
            AlbumSource.YOUTUBE_PLAYLIST -> youTubePlaylistTracks(detail)
            AlbumSource.YOUTUBE -> youTubeTracks(detail)
        }
    }

    /**
     * The Liked list as Library › Liked lists it unfiltered: every service's likes and Stash's own, each song once,
     * the newest like first (synced likes, which carry no like time, after them in their sync order). The card is
     * the whole list even when it was played narrowed to one service, as its title and count say. The SoundCloud
     * rule and the order are LibraryViewModel's (likedTracks, sortLikedTracks): change them together.
     */
    private suspend fun likedTracks(): List<Track> {
        val stash = musicRepository.getPlaylistsByType(PlaylistType.STASH_LIKED).first()
        val session = tokenManager.soundCloudSession.first()
        val external = musicRepository.getPlaylistsByType(PlaylistType.LIKED_SONGS).first().filter { playlist ->
            playlist.source != MusicSource.SOUNDCLOUD || session == null ||
                SoundCloudPlaylistIds.belongsTo(playlist.sourceId, session.userId)
        }
        val tracks = (stash + external)
            .flatMap { musicRepository.getShownTracksByPlaylist(it.id).first() }
            .distinctBy { it.id }
        val (stamped, synced) = tracks.partition { it.likedAt() != null }
        return stamped.sortedByDescending { it.likedAt() } + synced
    }

    private fun Track.likedAt(): Long? = listOfNotNull(stashLikedAt, spotifySavedAt, ytMusicSavedAt, lastFmLovedAt).maxOrNull()

    internal companion object {
        private const val TAG = "RecentPlayTracks"

        /** A YouTube Music album's songs as its page queues them (synthetic ids the player swaps for library ids). */
        fun youTubeTracks(detail: AlbumDetail): List<Track> =
            detail.tracks.filter { it.videoId.isNotBlank() }.map { t ->
                Track(
                    id = t.videoId.hashCode().toLong(),
                    title = t.title,
                    artist = t.artist.ifBlank { detail.artist },
                    album = detail.title,
                    durationMs = (t.durationSeconds * 1000.0).toLong(),
                    albumArtUrl = t.thumbnailUrl ?: detail.thumbnailUrl,
                    youtubeId = t.videoId,
                    source = MusicSource.YOUTUBE,
                    isStreamable = true,
                )
            }

        /**
         * A YouTube Music playlist's songs as its page queues them: each with its own artist ("Unknown Artist" when
         * YouTube names none, never the playlist's maker) and its own album (none rather than the playlist's name).
         */
        fun youTubePlaylistTracks(detail: AlbumDetail): List<Track> =
            detail.tracks.filter { it.videoId.isNotBlank() }.map { t ->
                Track(
                    id = t.videoId.hashCode().toLong(),
                    title = t.title,
                    artist = t.artist.ifBlank { SCANNED_UNKNOWN_ARTIST },
                    album = t.album.orEmpty(),
                    durationMs = (t.durationSeconds * 1000.0).toLong(),
                    albumArtUrl = t.thumbnailUrl ?: detail.thumbnailUrl,
                    youtubeId = t.videoId,
                    source = MusicSource.YOUTUBE,
                    isStreamable = true,
                )
            }

        /** A Qobuz album's songs before they are kept: no video id, id 0 until [MusicRepository.ensureTrackPersisted]. */
        fun qobuzTracks(detail: AlbumDetail): List<Track> =
            detail.tracks.map { t ->
                Track(
                    id = 0L,
                    title = t.title,
                    artist = t.artist.ifBlank { detail.artist },
                    album = detail.title,
                    durationMs = (t.durationSeconds * 1000.0).toLong(),
                    albumArtUrl = t.thumbnailUrl ?: detail.thumbnailUrl,
                    youtubeId = null,
                    source = MusicSource.YOUTUBE,
                    isStreamable = true,
                )
            }

        /**
         * A Tidal album's songs as its page queues them (AlbumDiscoveryViewModel.synthesizeDomainTracks): kept like
         * Qobuz's, each naming its recording (ISRC) and which twin it is (explicit), so the play finds its cached `td:` id.
         */
        fun tidalTracks(detail: AlbumDetail): List<Track> =
            qobuzTracks(detail).zip(detail.tracks) { track, t -> track.copy(isrc = t.isrc, explicit = t.explicit) }
    }
}
