package com.stash.core.data.repository

import com.stash.core.data.album.SavedAlbums
import com.stash.core.model.MusicSource
import com.stash.core.model.Playlist
import com.stash.core.model.PlaylistType

/**
 * The playlists whose name is the listener's to change: one made in Stash, brought in from a link or a file, made by Stash
 * Bot, or mirrored from another device. Not one that syncs from Spotify, YouTube Music or SoundCloud (each sync writes the
 * service's name back), not a saved album (its name is the release's), and not a mix or the likes, which Stash names.
 *
 * A followed mix looks like one of these but follows its owner's name while the follow is active:
 * [MusicRepository.renamePlaylist] checks that, and screens know it as "read-only".
 */
object OwnPlaylists {
    fun canRename(type: PlaylistType, source: MusicSource, sourceId: String): Boolean =
        type == PlaylistType.CUSTOM && source == MusicSource.BOTH && !SavedAlbums.isSavedAlbum(type, source, sourceId)

    fun canRename(playlist: Playlist): Boolean = canRename(playlist.type, playlist.source, playlist.sourceId)
}
