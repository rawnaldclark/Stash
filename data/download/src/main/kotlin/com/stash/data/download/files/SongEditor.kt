package com.stash.data.download.files

import android.net.Uri
import android.util.Log
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.library.SongEdit
import com.stash.core.data.library.SongEdits
import com.stash.core.data.mapper.toDomain
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** The cover an edit gives a song. */
sealed interface NewCover {
    /** The one it has. */
    data object Same : NewCover

    /** A picture from the phone, read by [SongEditor.readPhoto]. */
    data class Photo(val file: File) : NewCover

    /** One of [CoverFinder]'s. */
    data class Found(val url: String) : NewCover
}

/** How an edit went. */
enum class EditResult {
    /** The library shows it, and that is all there was to do. */
    SAVED,

    /** The library shows it; its file is next ([SongEditor.writeFile]). */
    FILE_NEXT,

    /** The new cover couldn't be fetched or read; nothing was changed. */
    COVER_FAILED,

    /** The song isn't in the library any more. */
    GONE,
}

/**
 * Edit details: the title, artist, album and cover the listener gives a song, and putting its first ones back.
 *
 * The song's row takes the new words, so every screen, search and list shows them, and [SongEdits] keeps the first ones. Who
 * could write over them asks there: a sync only ever writes a cover's address, which the row's cover file stands before; the
 * YouTube canonicalizer keeps the listener's words; a new download keeps the chosen cover ([DownloadedArtRecorder],
 * [AlbumArtCache]) and gets the words after it ([SongFileWriter]); and the player shows them in place of a catalog's.
 *
 * A chosen cover is kept as every song's is ([DownloadedArtStore]), and always square: a video frame's shape would have
 * [DownloadedArtKeeper] look for an album's cover to put in its place.
 *
 * The work runs in this class's own scope: closing the sheet doesn't stop a file halfway.
 */
@Singleton
class SongEditor internal constructor(
    private val trackDao: TrackDao,
    private val edits: SongEdits,
    private val artStore: DownloadedArtStore,
    private val albumArtCache: AlbumArtCache,
    private val pictures: SquarePicture,
    private val files: SongFileWriter,
    private val scope: CoroutineScope,
) {
    @Inject constructor(
        trackDao: TrackDao,
        edits: SongEdits,
        artStore: DownloadedArtStore,
        albumArtCache: AlbumArtCache,
        pictures: SquarePicture,
        files: SongFileWriter,
    ) : this(trackDao, edits, artStore, albumArtCache, pictures, files, CoroutineScope(SupervisorJob() + Dispatchers.IO))

    /** [track] as its row has it; [edited]: its first details can be put back; [hasFile]: a download of it can say the same. */
    data class Details(val track: Track, val edited: Boolean, val hasFile: Boolean)

    private val lock = Mutex()

    /** The library's song behind [track], or null when there is none to edit (a search result, a song in the listener's own cloud). */
    suspend fun details(track: Track): Details? {
        val row = trackDao.getById(track.id) ?: return null
        // A song played without being saved carries a number made from its video's id, which could be another song's row.
        if (track.youtubeId != null && row.youtubeId != null && track.youtubeId != row.youtubeId) return null
        // Its names come from its file in the cloud, with every scan.
        if (row.source == MusicSource.CLOUD || row.source == MusicSource.DEVICE) return null
        return Details(row.toDomain(), edited = edits.of(row.id) != null, hasFile = row.isDownloaded && !row.filePath.isNullOrBlank())
    }

    /** The picture at [uri], cut square, in a file for the sheet to show and [save] to take; null when it can't be read. */
    suspend fun readPhoto(uri: Uri): File? = pictures.fromPhone(uri)

    suspend fun save(trackId: Long, title: String, artist: String, album: String, cover: NewCover, changeFile: Boolean): EditResult = inOwnScope {
        val row = trackDao.getById(trackId) ?: return@inOwnScope EditResult.GONE
        val chosen = when (cover) {
            NewCover.Same -> null
            is NewCover.Photo -> keep(cover.file) ?: return@inOwnScope EditResult.COVER_FAILED
            is NewCover.Found -> keep(albumArtCache.resolveArt(Track(title = title, artist = artist, albumArtUrl = cover.url)))
                ?: return@inOwnScope EditResult.COVER_FAILED
        }
        val newTitle = title.trim()
        val newArtist = artist.trim()
        val newAlbum = album.trim()
        val hasFile = row.isDownloaded && !row.filePath.isNullOrBlank()
        val file = changeFile && hasFile
        // An earlier edit's cover that stayed out of the file goes in with this one.
        var owesCover = chosen != null
        // Before the row: from here on nothing goes over the listener's words.
        edits.change(trackId) { earlier ->
            val before = earlier ?: SongEdit(row.title, row.artist, row.album, row.albumArtist, row.albumArtPath)
            owesCover = chosen != null || (before.cover != null && !before.coverInFile)
            before.copy(
                cover = chosen ?: before.cover,
                // With no file yet there was nothing to ask: one downloaded later says what the song says.
                inFile = before.inFile || file || !hasFile,
                named = newTitle != before.title || newArtist != before.artist || newAlbum != before.album,
            )
        }
        trackDao.setSongDetails(
            trackId = trackId,
            title = newTitle,
            artist = newArtist,
            album = newAlbum,
            // An album by the song's own artist stays so; one by somebody else ("Various Artists") keeps its name.
            albumArtist = if (row.albumArtist.isNotBlank() && row.albumArtist == row.artist) newArtist else row.albumArtist,
            albumArtPath = chosen ?: row.albumArtPath,
        )
        if (!file) return@inOwnScope EditResult.SAVED
        edits.oweFile(trackId, cover = owesCover)
        EditResult.FILE_NEXT
    }

    /** The song's first title, artist, album and cover again; its file gets back what an edit changed in it. */
    suspend fun putBack(trackId: Long): EditResult = inOwnScope {
        val row = trackDao.getById(trackId) ?: return@inOwnScope EditResult.GONE
        val first = edits.of(trackId) ?: return@inOwnScope EditResult.SAVED
        trackDao.setSongDetails(
            trackId = trackId,
            title = first.title,
            artist = first.artist,
            album = first.album,
            albumArtist = first.albumArtist,
            // With no cover file of its own the song shows its cover's address again.
            albumArtPath = if (first.cover == null) row.albumArtPath else first.artPath?.takeIf { File(it).isFile },
        )
        val owes = edits.putBack(trackId)
        if (owes && row.isDownloaded && !row.filePath.isNullOrBlank()) EditResult.FILE_NEXT else EditResult.SAVED
    }

    /** What the listener chose for song [trackId]; null when nothing, or once it is put back. */
    suspend fun chosen(trackId: Long): SongEdit? = edits.of(trackId)

    /** After [EditResult.FILE_NEXT]: the song's file, which can take a few seconds. */
    suspend fun writeFile(trackId: Long): SongFileWriter.Written = inOwnScope { files.write(trackId) }

    /** [picture] among the covers kept for good, square; null when it isn't one that can be read. */
    private suspend fun keep(picture: File?): String? {
        val bytes = withContext(Dispatchers.IO) { picture?.takeIf { it.isFile }?.readBytes() } ?: return null
        val square = pictures.square(bytes) ?: return null
        return withContext(Dispatchers.IO) { artStore.save(square) }
    }

    private suspend fun <T> inOwnScope(work: suspend () -> T): T = scope.async {
        lock.withLock {
            try {
                work()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("SongEditor", "an edit failed: ${e.javaClass.simpleName}: ${e.message}")
                throw e
            }
        }
    }.await()
}
