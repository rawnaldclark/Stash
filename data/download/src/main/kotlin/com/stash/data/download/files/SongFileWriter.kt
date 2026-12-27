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
import com.stash.core.data.library.FileWords
import com.stash.core.data.library.SongEdit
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
 * Puts what the listener chose for a song ([SongEditor]) into its file: the title, artist or album they changed, and the cover
 * when they chose one. The rest of the file stays its own: its names can be a catalog's, better than the library's, and an
 * album the library doesn't know is no reason to take it out. Putting the original back gives the file back the names it had
 * ([SongEdit.fileWords]).
 *
 * A song downloaded again, or its better copy, comes with its own names, as any download does ([MetadataEmbedder]); the
 * listener's go in after it. Which files are owed that is in [SongEdits], so an app closed halfway writes them at its next
 * start.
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
        var last = Written.DONE
        // Again when the song was edited while its file was being written.
        repeat(MOST_TIMES) {
            val withCover = edits.owedFiles()[trackId] ?: return@withLock last
            val row = trackDao.getById(trackId)
            val path = row?.filePath
            if (row == null || !row.isDownloaded || path.isNullOrBlank()) {
                // The next download of a song the listener named gets their words, and may be about to land.
                if (row == null || edits.of(trackId)?.inFile != true) edits.filePaid(trackId)
                return@withLock Written.NO_FILE
            }
            if (guard.inUse(trackId) || gate.heldBy != null) {
                scheduleLater()
                return@withLock Written.LATER
            }
            val edit = edits.of(trackId)
            last = try {
                val cover = if (withCover) coverOf(row.toDomain()) else null
                if (path.startsWith("content://")) writeInFolder(row, edit, cover) else writeInto(File(path), row, edit, cover)
                trackDao.setMetadataEmbeddedAt(trackId, System.currentTimeMillis())
                Written.DONE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "the file of $trackId couldn't be written: ${e.javaClass.simpleName}: ${e.message}")
                Written.FAILED
            }
            if (chosen(trackDao.getById(trackId), edits.of(trackId)) == chosen(row, edit)) {
                edits.filePaid(trackId)
                return@withLock last
            }
        }
        scheduleLater()
        last
    }

    /** What decides what a song's file is to say. */
    private fun chosen(row: TrackEntity?, edit: SongEdit?) = listOf(row?.title, row?.artist, row?.album, row?.albumArtPath, edit?.inFile, edit == null)

    private suspend fun coverOf(track: Track): File? =
        track.albumArtPath?.let(::File)?.takeIf { it.isFile } ?: albumArtCache.resolveArt(track)

    /** [file], [row]'s own or a copy of it, says what [edit] chose; with none, what it said before one. False when it did already. */
    private suspend fun writeInto(file: File, row: TrackEntity, edit: SongEdit?, cover: File?): Boolean {
        val now = embedder.readWords(file)
        val held = edit?.takeIf { it.written != null } ?: edits.backOf(row.id)
        // Names the last edit didn't leave there are the file's own: it is a newer download.
        val own = held?.fileWords?.takeIf { held.written == now } ?: now
        val goal = if (edit?.inFile == true) own.with(edit, row) else own
        val change = WordChange.between(now, goal)
        // Noted first: were the app closed right after the write, the file's own names would be lost.
        if (edit != null) edits.change(row.id) { it?.copy(fileWords = own, written = goal) }
        val changes = !change.isEmpty || cover != null
        if (changes) embedder.changeWords(file, row.toDomain(), change, cover)
        if (edit != null) {
            val left = if (change.isEmpty) now else embedder.readWords(file)
            edits.change(row.id) { it?.copy(written = left, coverInFile = it.coverInFile || (cover != null && it.cover != null)) }
        }
        return changes
    }

    private suspend fun writeInFolder(row: TrackEntity, edit: SongEdit?, cover: File?) {
        val old = row.filePath.orEmpty()
        val document = DocumentFile.fromSingleUri(context, Uri.parse(old)) ?: throw IOException("not a document")
        val format = document.name?.substringAfterLast('.', "")?.lowercase()?.takeIf(FileOrganizer::isSafeFormat) ?: throw IOException("no known format")
        val copy = File(organizer.getTempDir(), "edit_${row.id}_${UUID.randomUUID().toString().take(8)}.$format")
        try {
            withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(document.uri)?.use { from -> copy.outputStream().use { from.copyTo(it) } }
            }
            if (copy.length() <= 0L || (document.length() > 0 && copy.length() != document.length())) throw IOException("couldn't be read whole")
            if (!writeInto(copy, row, edit, cover)) return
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

        /** Writes in a row for a song edited again meanwhile; the next pass has the rest. */
        const val MOST_TIMES = 3
    }
}

/** These names with what the listener changed: [edit] has the song's first ones, [row] its present ones. */
internal fun FileWords.with(edit: SongEdit, row: TrackEntity): FileWords {
    val newArtist = row.artist != edit.artist
    return FileWords(
        title = if (row.title != edit.title) row.title else title,
        artist = if (newArtist) row.artist else artist,
        album = if (row.album != edit.album) row.album else album,
        // An album by the song's own artist stays so; one by somebody else, or by nobody named, keeps that.
        albumArtist = if (newArtist && albumArtist.isNotBlank() && (albumArtist == artist || albumArtist == edit.artist)) row.artist else albumArtist,
    )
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

    /** One pass is queued at a time; [after]: one more after it, for a file that has only now come. */
    fun schedule(context: Context, after: Boolean = false) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_WORK_NAME,
            if (after) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP,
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
