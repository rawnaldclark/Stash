package com.stash.feature.library.allsongs

import android.content.Context
import com.stash.core.data.blocklist.BlocklistGuard
import com.stash.core.data.db.dao.ScannedSongDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.ScanFolderEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.library.RemovedDeviceFiles
import com.stash.core.data.repository.MusicRepository
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import com.stash.data.download.files.DownloadedArtStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps the library in step with the scanner: each scanned song gets a DEVICE library row that
 * points at the original file (nothing is copied). Call it under the scan lock. Lyrics come as for any song: when it
 * plays, or with Settings' button for all that are missing. A folder can hold thousands, so none are asked for here.
 */
@Singleton
class ScannedLibrarySync @Inject constructor(
    @ApplicationContext private val context: Context,
    private val scannedDao: ScannedSongDao,
    private val trackDao: TrackDao,
    private val musicRepository: MusicRepository,
    private val covers: ScannedCoverStore,
    private val blocklistGuard: BlocklistGuard,
) {
    /** The library keeps its own copy of a cover: the scanner sweeps the ones it no longer uses. */
    private val artStore = DownloadedArtStore(context)

    /** Adds scanned songs the library lacks, and drops the rows of files a rescan found gone. */
    suspend fun sync() = withContext(Dispatchers.IO) {
        trackDao.markScannedRowsAsDevice()
        val scanned = scannedDao.observeSongs().first()
        val scannedUris = scanned.mapTo(HashSet()) { it.uri }

        for (folder in scannedDao.getFolders()) {
            trackDao.getDeviceTracksUnder(documentPrefix(folder))
                .filter { it.filePath !in scannedUris }
                .forEach { remove(it) }
        }

        val inLibrary = trackDao.getAllFilePaths().mapTo(HashSet()) { sameFile(it) }
        val removed = RemovedDeviceFiles.all(context)
        scanned.filter { sameFile(it.uri) !in inLibrary && it.uri !in removed }.forEach { song ->
            if (blocklistGuard.isBlocked(song.artist, song.title, null, null)) return@forEach
            val art = song.albumArtPath
                ?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { artStore.save(covers.file(it).readBytes()) }.getOrNull() }
            musicRepository.insertTrack(
                Track(
                    title = song.title,
                    artist = song.artist,
                    album = song.album,
                    durationMs = song.durationMs,
                    filePath = song.uri,
                    fileFormat = song.fileFormat,
                    fileSizeBytes = song.fileSizeBytes,
                    albumArtPath = art,
                    dateAdded = song.dateAdded,
                    source = MusicSource.DEVICE,
                    isDownloaded = true,
                    // Marked as tagged so Stash never writes into the user's file on its own.
                    metadataEmbeddedAt = System.currentTimeMillis(),
                ),
            )
        }
    }

    /** Takes a removed folder's songs out of the library. The files are left alone. */
    suspend fun removeFolder(folder: ScanFolderEntity) = withContext(Dispatchers.IO) {
        RemovedDeviceFiles.forgetUnder(context, documentPrefix(folder))
        trackDao.getDeviceTracksUnder(documentPrefix(folder)).forEach { remove(it) }
    }

    /** The row only, never the file. */
    private suspend fun remove(track: TrackEntity) = trackDao.delete(track)

    /**
     * One name for a file however it was reached: Music and Music/Stash, picked apart, give the same file two addresses,
     * and a folder that holds Stash's own would list every download a second time.
     */
    private fun sameFile(uri: String): String {
        if (!uri.startsWith("content://")) return uri
        val document = uri.substringAfter("/document/", "")
        return if (document.isEmpty()) uri else uri.removePrefix("content://").substringBefore('/') + "/" + document
    }

    private fun documentPrefix(folder: ScanFolderEntity) = "${folder.treeUri}/document/"
}
