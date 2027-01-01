package com.stash.core.data.blocklist

import android.util.Log
import androidx.room.withTransaction
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.dao.DownloadQueueDao
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.TrackBlocklistDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.dao.artUsedByAnotherTrack
import com.stash.core.data.db.dao.fileUsedByAnotherTrack
import com.stash.core.data.db.entity.TrackBlocklistEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.library.CanonicalRecomputeState
import com.stash.core.data.library.FirstNames
import com.stash.core.data.sync.TrackMatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * v0.9.15: Where a block originated. Used for telemetry attribution and
 * the Settings UI's "blocked from N" label.
 */
enum class BlockSource {
    NOW_PLAYING, CONTEXT_MENU, PLAYLIST_DELETE,
    MIGRATION_V19, INTEGRITY_WORKER, FAILED_DOWNLOADS, OTHER
}

/**
 * v0.9.15: Single chokepoint for blocklist enforcement. Every track-source
 * flow (sync, mix, discovery, search, download, swap, failed-match) consults
 * this guard via [isBlocked] before inserting / queueing / linking. The
 * block action [block] runs atomically inside a Room transaction so the
 * user can't end up with an orphaned file or stale playlist_tracks rows.
 *
 * Identity-keyed: a block survives `tracks` row churn, source-switches,
 * and canonical-normaliser disagreements that produce duplicate rows.
 */
@Singleton
class BlocklistGuard @Inject constructor(
    private val database: StashDatabase,
    private val blocklistDao: TrackBlocklistDao,
    private val trackDao: TrackDao,
    private val playlistDao: PlaylistDao,
    private val downloadQueueDao: DownloadQueueDao,
    private val fileDeleter: FileDeleter,
    private val matcher: TrackMatcher,
    private val canonicalRecompute: CanonicalRecomputeState,
    /** The lyrics files beside a song, which go with its file. Null only in tests that don't need it. */
    private val lyricsFiles: com.stash.core.data.files.SongLyricsFiles? = null,
) {

    /** Identity check by raw fields. Used by sync workers reading from snapshots. */
    suspend fun isBlocked(
        artist: String,
        title: String,
        spotifyUri: String?,
        youtubeId: String?,
    ): Boolean {
        val key = BlocklistKey.of(artist, title, matcher)
        return blocklistDao.isBlocked(key, spotifyUri, youtubeId)
    }

    /** Identity check by trackId (looks up the row, then forwards). A renamed song goes by the names it came with. */
    suspend fun isBlockedByTrackId(trackId: Long): Boolean {
        val track = trackDao.getById(trackId) ?: return false
        return isBlocked(FirstNames.artistOf(track), FirstNames.titleOf(track), track.spotifyUri, track.youtubeId)
    }

    /**
     * Whether a row stored under these canonical words would have a blocked key: the words'
     * `artist|title` ([BlocklistKey.fromStoredCanonicals]) is on the blocklist, which is what the
     * library lists hide by and the integrity sweep deletes by. Ids are not consulted.
     */
    suspend fun isKeyBlocked(canonicalTitle: String, canonicalArtist: String): Boolean =
        blocklistDao.findByKey(BlocklistKey.fromStoredCanonicals(canonicalArtist, canonicalTitle)) != null

    /**
     * Whether blocking [track] would reach another row that a playlist other than [exceptPlaylistId] holds: the key is the
     * song's words, so the same song from the other service, or another version of it, goes by the same one. The library
     * would hide that row while the block stands, and the next sync would take it out of its synced playlists. A song the
     * listener renamed goes by the names it came with, as [block] keeps it.
     */
    suspend fun reachesSongInAnotherPlaylist(track: TrackEntity, exceptPlaylistId: Long): Boolean =
        trackDao.findAllByCanonicalIdentity(
            title = matcher.canonicalTitle(FirstNames.titleOf(track)),
            artist = matcher.canonicalArtist(FirstNames.artistOf(track)),
        ).any { it.id != track.id && trackDao.countOtherPlaylistsClaimingTrack(it.id, exceptPlaylistId) > 0 }

    /**
     * Atomic block. Inserts a blocklist entry, hard-deletes every
     * `playlist_tracks` row referencing this track id, deletes any
     * `download_queue` rows, deletes the audio (its download, see
     * [fileToDeleteWithBlock]), lyrics and art files, and deletes
     * the `tracks` row itself. Row deletes happen in one Room transaction.
     *
     * File deletes happen OUTSIDE the transaction to avoid holding a write
     * lock across slow I/O. If a file delete fails (e.g. storage unmounted),
     * row deletes still proceed and we accept an orphaned file on disk —
     * the current integrity worker does NOT walk the music directory
     * looking for orphans, so add a periodic file-orphan sweep separately
     * if that ever becomes a real issue.
     *
     * A song the listener renamed (Edit details) is blocked by the names it came with, as its stored canonical words are: that
     * is how a sync brings it again. By theirs it would come back, and a song that really has that name would be hidden. The
     * list of blocked songs shows theirs.
     */
    suspend fun block(track: TrackEntity, source: BlockSource) {
        val key = BlocklistKey.of(FirstNames.artistOf(track), FirstNames.titleOf(track), matcher)
        val entry = TrackBlocklistEntity(
            canonicalKey = key,
            artist = track.artist,
            title = track.title,
            spotifyUri = track.spotifyUri,
            youtubeId = track.youtubeId,
            blockedAt = System.currentTimeMillis(),
            blockedFrom = source.name,
        )
        // Not a file another song still plays from (two rows can share one).
        track.fileToDeleteWithBlock()?.takeUnless { trackDao.fileUsedByAnotherTrack(it, track.id) }?.let { path ->
            fileDeleter.delete(path)
            lyricsFiles?.deleteBeside(track.id, path)
        }
        // Nor a cover another song still shows (an album's songs share one cover file).
        track.albumArtPath?.takeUnless { trackDao.artUsedByAnotherTrack(it, track.id) }?.let(fileDeleter::delete)

        val playlistIds = database.withTransaction {
            val heldBy = playlistDao.playlistIdsForTrack(track.id)
            blocklistDao.insert(entry)
            playlistDao.deleteAllCrossRefsForTrack(track.id)
            downloadQueueDao.deleteByTrackId(track.id)
            trackDao.deleteById(track.id)
            // Every Spotify playlist is read in full at the next sync. A full sync
            // filters the song by its key everywhere, including a twin row of it
            // (another upload or version) that only another playlist holds; that
            // playlist's own rows didn't move, so a skip would keep the twin
            // (see SpotifyMirrorStamp). Blocks are rare; one full read is cheap.
            // Not the saved albums: one that held the song lost the row (its stamp
            // stops matching), and the album lists hide a blocked twin by its key.
            playlistDao.forgetSpotifyPlaylistStamps()
            heldBy
        }
        // The Library cards show a stored count; every playlist that held the song loses one.
        // After the commit, so the recount reads the rows without it.
        playlistIds.forEach { id ->
            playlistDao.updateTrackCount(id, trackDao.getByPlaylist(id, includeStreamable = true).first().size)
        }
        Log.d(TAG, "Blocked '${track.artist} - ${track.title}' (id=${track.id}, source=$source)")
    }

    /**
     * Remove the block. Used by the Settings unblock action. A song saved while this key was
     * blocked kept its exact words (so the blocklist couldn't match and sweep it); a fresh
     * re-key run gives it the shared words again, or sync wouldn't find it and would add a twin.
     *
     * Every Spotify playlist is read in full at the next sync: an unblocked song goes back into
     * the playlists that hold it on Spotify, and which ones those are isn't known here (its links
     * were deleted with the block). A playlist unchanged since its last sync would otherwise be
     * skipped and never get the song back (see SpotifyMirrorStamp). In one transaction with the
     * unblock, so a sync can never see the song unblocked with the stamps still trusted.
     */
    suspend fun unblock(canonicalKey: String) {
        database.withTransaction {
            blocklistDao.deleteByKey(canonicalKey)
            playlistDao.forgetSpotifyPlaylistStamps()
            // The saved albums the song may be on, not every one (a big library has thousands).
            playlistDao.forgetSpotifyAlbumStampsForUnblock(canonicalKey.substringBefore('|'))
        }
        canonicalRecompute.rearm()
    }

    /** UI feed for the Blocked Songs viewer. */
    fun observeBlocklist(): Flow<List<TrackBlocklistEntity>> = blocklistDao.observeAll()

    /** Reactive count for the Sync-tab "Blocked Songs" badge. */
    fun observeCount(): Flow<Int> = blocklistDao.observeCount()

    private companion object {
        const val TAG = "BlocklistGuard"
    }
}
