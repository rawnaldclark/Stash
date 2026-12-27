package com.stash.data.download.files

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.library.SongEdits
import com.stash.core.data.mapper.toDomain
import com.stash.core.model.Track
import com.stash.data.download.backfill.TagPassGuard
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Makes an edited song's file say what its row says ([SongEditor]): its title, artist, album and, when the edit changed it,
 * its cover. Which files are owed that is in [SongEdits], so an app closed halfway writes them at its next start.
 *
 * A file that is playing or next up is left for later, as [com.stash.data.download.backfill.TagLookupPassWorker] leaves it: the
 * player reads it by position, and new tags move the audio. So is every file while the library is being moved.
 *
 * A file in a folder the listener chose (`content://`) is copied to the phone, tagged there, and saved over the old one the way
 * an upgrade is ([FileOrganizer.commitDownload]: the new file is whole before the old one goes).
 */
@Singleton
class SongFileWriter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val trackDao: TrackDao,
    private val edits: SongEdits,
    private val embedder: MetadataEmbedder,
    private val albumArtCache: AlbumArtCache,
    private val organizer: FileOrganizer,
    private val guard: TagPassGuard,
    private val gate: LibraryRewriteGate,
) {
    enum class Written { DONE, LATER, FAILED, NO_FILE }

    /** Test seam: asks for the later pass (WorkManager). */
    internal var scheduleLater: () -> Unit = { SongFileWork.schedule(context) }

    private val lock = Mutex()

    suspend fun write(trackId: Long): Written = lock.withLock {
        val withCover = edits.owedFiles()[trackId] ?: return@withLock Written.DONE
        val row = trackDao.getById(trackId)
        val path = row?.filePath
        if (row == null || !row.isDownloaded || path.isNullOrBlank()) {
            edits.filePaid(trackId)
            return@withLock Written.NO_FILE
        }
        if (guard.inUse(trackId) || gate.heldBy != null) {
            scheduleLater()
            return@withLock Written.LATER
        }
        val written = try {
            val track = row.toDomain()
            val cover = if (withCover) coverOf(track) else null
            if (path.startsWith("content://")) writeInFolder(row, track, cover) else embedder.embedMetadataReporting(File(path), track, cover, exact = true)
            trackDao.setMetadataEmbeddedAt(trackId, System.currentTimeMillis())
            Written.DONE
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "the file of $trackId couldn't be written: ${e.javaClass.simpleName}: ${e.message}")
            Written.FAILED
        }
        edits.filePaid(trackId)
        written
    }

    private suspend fun coverOf(track: Track): File? =
        track.albumArtPath?.let(::File)?.takeIf { it.isFile } ?: albumArtCache.resolveArt(track)

    private suspend fun writeInFolder(row: TrackEntity, track: Track, cover: File?) {
        val old = row.filePath.orEmpty()
        val document = DocumentFile.fromSingleUri(context, Uri.parse(old)) ?: throw IOException("not a document")
        val format = document.name?.substringAfterLast('.', "")?.lowercase()?.takeIf(FileOrganizer::isSafeFormat) ?: throw IOException("no known format")
        val copy = File(organizer.getTempDir(), "edit_${row.id}_${UUID.randomUUID().toString().take(8)}.$format")
        try {
            withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(document.uri)?.use { from -> copy.outputStream().use { from.copyTo(it) } }
            }
            if (copy.length() <= 0L || (document.length() > 0 && copy.length() != document.length())) throw IOException("couldn't be read whole")
            embedder.embedMetadataReporting(copy, track, cover, exact = true)
            val (artist, album, title) = wordsOfItsName(row, format)
            val saved = organizer.commitDownload(copy, artist, album, title, format, trackId = row.id).filePath
            if (saved == old) return
            trackDao.healFilePath(row.id, saved)
            if (trackDao.countOtherTracksWithFilePath(old, row.id) == 0) document.delete()
        } finally {
            copy.delete()
        }
    }

    /**
     * The words the song's file is named by, so the new one takes its place and its lyrics file stays beside it: the first ones,
     * unless the library was tidied into the new ones since.
     */
    private suspend fun wordsOfItsName(row: TrackEntity, format: String): Triple<String, String, String> {
        val now = Triple(row.artist, row.album, row.title)
        val first = edits.of(row.id)?.let { Triple(it.artist, it.album, it.title) } ?: now
        for (words in listOf(first, now).distinct()) {
            val (artist, album, title) = words
            val place = organizer.plannedPaths(artist, album, title, format, row.id, listOf(null)).first()
            // The library is on the phone now: this file is in a folder Stash left.
            if (place?.startsWith("/") == true) throw IOException("not in Stash's folder any more")
            if (place == row.filePath) return words
        }
        return first
    }

    private companion object {
        const val TAG = "SongFileWriter"
    }
}

/** Writes the files that were in use when their songs were edited; again a little later while one still is. */
@HiltWorker
class SongFileWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val edits: SongEdits,
    private val writer: SongFileWriter,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        var waiting = false
        for (trackId in edits.owedFiles().keys) if (writer.write(trackId) == SongFileWriter.Written.LATER) waiting = true
        return if (waiting) Result.retry() else Result.success()
    }
}

/** Starts [SongFileWorker]. */
object SongFileWork {
    const val UNIQUE_WORK_NAME = "song_file_edits"

    /** One pass is queued at a time. */
    fun schedule(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<SongFileWorker>()
                .setInitialDelay(1, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 1, TimeUnit.MINUTES)
                .build(),
        )
    }

    /** At app start: a file may be owed from an app that was closed while it wrote. */
    suspend fun scheduleIfOwed(context: Context, edits: SongEdits) {
        if (edits.owedFiles().isNotEmpty()) schedule(context)
    }
}
