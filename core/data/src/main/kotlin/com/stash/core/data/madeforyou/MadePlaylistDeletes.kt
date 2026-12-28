package com.stash.core.data.madeforyou

import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.mapper.toDomain
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.weblink.mirror.MirrorEngine
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Deletes a playlist Stash Bot made, from its card on Home and from its own page. The playlist goes the way Library's
 * "Remove Playlist" takes one: its songs stay (it is made of the listener's own as well as new ones, so deleting it must never
 * delete a song's file), and a download left in no other playlist moves to Your Downloads.
 */
@Singleton
class MadePlaylistDeletes @Inject constructor(
    private val playlists: PlaylistDao,
    private val music: MusicRepository,
    private val mirror: MirrorEngine,
) {
    /** Reads what mirrors with the listener's other devices (no network), so [goesEverywhere] knows when it is asked. */
    suspend fun prepare() {
        if (mirror.status.value.config == null) mirror.load()
    }

    /** Whether deleting [playlistId] here deletes it on all the listener's devices (a Stash account's space): said before it goes. */
    fun goesEverywhere(playlistId: Long): Boolean = mirror.deleteGoesEverywhere(playlistId)

    /** Deletes [playlistId]. False when it isn't one Stash Bot made; true when it is gone, or was already. */
    suspend fun delete(playlistId: Long): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        val playlist = playlists.getById(playlistId) ?: return@withContext true
        if (!playlist.sourceId.startsWith(MadeForYou.SOURCE_PREFIX)) return@withContext false
        // As Library's Remove: with no account the other devices keep theirs, in an account's space it goes from every device
        mirror.beforeDelete(playlistId, everywhere = false)
        music.removePlaylist(playlist.toDomain())
        true
    }
}
