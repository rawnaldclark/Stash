package com.stash.core.data.library.duplicates

import com.stash.core.common.TrackCanonical
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.CloudAccountEntity
import com.stash.core.data.db.entity.CloudFolderEntity
import com.stash.core.data.db.entity.CloudItemEntity
import com.stash.core.data.db.entity.CloudUploadEntity
import com.stash.core.data.db.entity.CloudUploadOrigin
import com.stash.core.data.db.entity.CloudUploadState
import com.stash.core.data.db.entity.DiscoveryQueueEntity
import com.stash.core.data.db.entity.DownloadQueueEntity
import com.stash.core.data.db.entity.ListeningEventEntity
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.db.entity.TrackSkipEventEntity
import com.stash.core.model.CloudProvider
import com.stash.core.model.DownloadStatus
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import java.time.Instant

/**
 * Rows for the duplicate tests, on a real in-memory [StashDatabase]. The song is the owner's
 * "Starting Over" by LSD and the Search for God (plan 2026-11-01 §2 (b)): a downloaded, liked row
 * with a video id, and id-less red stubs of it that Stash Mix discovery filed.
 */
internal class DuplicateFixtures(private val db: StashDatabase) {

    suspend fun song(
        title: String = TITLE,
        artist: String = ARTIST,
        lengthMs: Long = 304_000L,
        youtubeId: String? = null,
        spotifyUri: String? = null,
        source: MusicSource = if (spotifyUri != null) MusicSource.SPOTIFY else MusicSource.YOUTUBE,
        file: String? = null,
        format: String = "opus",
        plays: Int = 0,
        likedAt: Long? = null,
        explicit: Boolean? = null,
        flagged: Boolean = false,
        isrc: String? = null,
    ): Long = db.trackDao().insert(
        TrackEntity(
            title = title, artist = artist, durationMs = lengthMs, youtubeId = youtubeId, spotifyUri = spotifyUri,
            source = source, filePath = file, isDownloaded = file != null, fileFormat = format, playCount = plays,
            stashLikedAt = likedAt, explicit = explicit, matchFlagged = flagged, isrc = isrc, isStreamable = true,
            canonicalTitle = TrackCanonical.title(title), canonicalArtist = TrackCanonical.artist(artist),
        ),
    )

    /** An id-less discovery stub: no video id, no Spotify id, red. */
    suspend fun stub(title: String = TITLE, lengthMs: Long = 304_000L, plays: Int = 0, explicit: Boolean? = null, file: String? = null): Long =
        song(title = title, lengthMs = lengthMs, plays = plays, explicit = explicit, file = file)

    suspend fun playlist(name: String, type: PlaylistType = PlaylistType.CUSTOM, source: MusicSource = MusicSource.BOTH): Long =
        db.playlistDao().insert(PlaylistEntity(name = name, source = source, sourceId = "test_$name", type = type))

    suspend fun member(playlistId: Long, trackId: Long, position: Int, userAdded: Boolean = false, removed: Boolean = false) {
        db.playlistDao().insertCrossRef(
            PlaylistTrackCrossRef(
                playlistId = playlistId, trackId = trackId, position = position, locallyAdded = userAdded,
                addedAt = Instant.ofEpochMilli(1_000L + position), removedAt = if (removed) Instant.ofEpochMilli(5_000L) else null,
            ),
        )
    }

    suspend fun play(trackId: Long, at: Long = 10_000L) {
        db.listeningEventDao().insert(ListeningEventEntity(trackId = trackId, startedAt = at))
    }

    suspend fun skip(trackId: Long, at: Long = 11_000L) {
        db.trackSkipEventDao().insert(TrackSkipEventEntity(trackId = trackId, skippedAt = at, positionMs = 1_000L))
    }

    suspend fun download(trackId: Long, status: DownloadStatus = DownloadStatus.PENDING, userRequested: Boolean = true): Long =
        db.downloadQueueDao().insert(DownloadQueueEntity(trackId = trackId, status = status, userRequested = userRequested))

    /** A Stash Mix recipe and a discovery row in [status] pointing at [trackId]: the stub is in that mix's pool. */
    suspend fun discovered(trackId: Long, status: String = DiscoveryQueueEntity.STATUS_DONE): Long {
        val recipe = db.stashMixRecipeDao().insert(StashMixRecipeEntity(name = "Daily Discover"))
        return db.discoveryQueueDao().insertIfNew(
            DiscoveryQueueEntity(recipeId = recipe, artist = ARTIST, title = TITLE, seedArtist = "Slowdive", status = status, trackId = trackId),
        )
    }

    fun count(sql: String): Int = db.openHelper.readableDatabase.query(sql).use { c -> c.moveToFirst(); c.getInt(0) }

    suspend fun row(id: Long): TrackEntity? = db.trackDao().getById(id)

    suspend fun link(playlistId: Long, trackId: Long): PlaylistTrackCrossRef? = db.playlistDao().getCrossRef(playlistId, trackId)

    private var driveAccountId: Long? = null

    /**
     * A connected Google Drive account with its "Saved from Stash" folder row and its picks row, as
     * Settings makes them. One per fixture: returns the same account id every time.
     */
    suspend fun driveAccount(): Long {
        driveAccountId?.let { return it }
        val dao = db.cloudDao()
        val account = dao.insertAccount(
            CloudAccountEntity(provider = CloudProvider.GOOGLE_DRIVE.id, remoteId = "me", displayName = "Me", connectedAt = 0L),
        )
        dao.insertFolder(CloudFolderEntity(accountId = account, itemId = UPLOADS_FOLDER, name = "Saved from Stash", path = "Stash", addedAt = 0L))
        dao.insertFolder(CloudFolderEntity(accountId = account, itemId = PICKS_FOLDER, name = "Picked in Google Drive", path = "", addedAt = 0L))
        return account.also { driveAccountId = it }
    }

    /**
     * [trackId]'s download backed up to Google Drive as file [driveFileId], left the way the
     * uploader leaves it: an upload row, the link to the Drive file (`CloudDao.linkUpload`: the
     * `cloud_items` row the Drive scan knows that file by), then the upload marked DONE.
     */
    suspend fun backUp(trackId: Long, driveFileId: String = "driveFile$trackId"): String {
        val dao = db.cloudDao()
        val account = driveAccount()
        val folder = dao.getFolders(account).first { it.itemId == UPLOADS_FOLDER }
        dao.putUpload(
            CloudUploadEntity(
                trackId = trackId, accountId = account, state = CloudUploadState.QUEUED.name,
                origin = CloudUploadOrigin.BACKUP.name, queuedAt = 1L, updatedAt = 1L,
            ),
        )
        val linked = dao.linkUpload(trackId, driveItem(trackId, account, folder.id, driveFileId))
        check(linked) { "the Drive file already belongs to another song" }
        dao.finishUpload(trackId, CloudUploadState.DONE.name, driveFileId, null, 3L)
        return driveFileId
    }

    /** A real cloud song: a CLOUD row that plays the Drive file [driveFileId] the user picked. */
    suspend fun cloudSong(title: String = TITLE, driveFileId: String = "pickedFile1"): Long {
        val dao = db.cloudDao()
        val account = driveAccount()
        val folder = dao.getFolders(account).first { it.itemId == PICKS_FOLDER }
        val id = song(title = title, source = MusicSource.CLOUD)
        dao.insertItem(driveItem(id, account, folder.id, driveFileId))
        return id
    }

    private fun driveItem(trackId: Long, account: Long, folderId: Long, driveFileId: String) = CloudItemEntity(
        trackId = trackId, accountId = account, folderId = folderId, itemId = driveFileId, name = "$driveFileId.opus",
        relativePath = "", parentItemId = null, cTag = "md5of$driveFileId", eTag = null, size = 1_000L,
        mimeType = "audio/ogg", seenGeneration = 0L, scannedAt = 2L,
    )

    companion object {
        const val TITLE = "Starting Over"
        const val ARTIST = "LSD and the Search for God"

        /** Google Drive's folder rows: songs Stash saved there, and files the user picked. */
        const val UPLOADS_FOLDER = "stash-uploads"
        const val PICKS_FOLDER = "picked"
    }
}
