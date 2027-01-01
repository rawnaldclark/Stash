package com.stash.data.lyrics.sidecar

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.LyricsEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.files.SongLyricsFiles
import com.stash.core.data.prefs.LibraryLayout
import com.stash.core.data.prefs.StoragePreference
import com.stash.core.model.MusicSource
import com.stash.data.download.files.LibraryLayoutResolver
import com.stash.data.lyrics.source.SpicyLyricsSource
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * v0.9.36 sidecar writer, extended for word-synced (TTML) lyrics.
 *
 * [write] NEVER deletes an `.lrc`. An earlier version did delete it once a track had `.ttml`, which
 * meant external-player users lost lyrics across most of their library the first time the TTML
 * upgrade ran. Now a TTML result writes `.ttml` AND `.lrc` (the LRC derived from the same fetch),
 * so external players (PowerAmp/VLC/Musicolet) keep working for new downloads too; a result with
 * no TTML (LRCLIB/KuGou/YT) just writes `.lrc`, same as before TTML existed.
 *
 * Two storage targets: internal ([writeFilesystemSidecar]) and SAF tree ([writeSafSidecar], keyed
 * off the audio's own directory — see [resolveSafLocation]).
 *
 * Write failure is non-fatal: [com.stash.data.lyrics.LyricsRepository] `runCatching`s it; the Room
 * row + `lyrics_fetched_at` stamp are the source of truth, the sidecar is a courtesy.
 */
@Singleton
class LyricsSidecarWriter @Inject constructor(
    private val trackDao: TrackDao,
    @ApplicationContext private val context: Context,
    private val storagePreference: StoragePreference,
    /** Finds the scanned folder a user's own file sits in (null in tests that don't need it). */
    private val scannedSongDao: com.stash.core.data.db.dao.ScannedSongDao? = null,
) {

    /** The track has no audio file to sit beside (it streams): [write] has nothing to do. */
    class NoDownloadedFileException(trackId: Long) : IOException("Track $trackId has no downloaded file")

    /**
     * Writes the sidecar(s) for [trackId] using [lyrics]. See class KDoc for which extension(s)
     * end up on disk. Disk/SAF I/O runs on [Dispatchers.IO], so callers may be on Main.
     *
     * Fails when both `syncedLrc`/`plainText` and `ttml` are null/blank, the track row is gone, or
     * (SAF) the tree URI is unset; throws [NoDownloadedFileException] when the track has no
     * [TrackEntity.filePath] (a stream: expected, and logged quietly by the repository).
     */
    suspend fun write(trackId: Long, lyrics: LyricsEntity): Unit = withContext(Dispatchers.IO) {
        refuseSpicy(trackId, lyrics)
        val ttml = lyrics.ttml?.takeUnless(String::isBlank)
        val hasLrcBody = !(lyrics.syncedLrc.isNullOrBlank() && lyrics.plainText.isNullOrBlank())
        if (ttml == null && !hasLrcBody) fail("No lyrics body for track $trackId")

        val track = trackDao.getById(trackId) ?: fail("Track $trackId no longer exists")
        val path = track.filePath ?: throw NoDownloadedFileException(trackId)

        if (ttml != null) {
            writeSidecarFile(track, path, ttml, "ttml", TTML_MIME)
            if (hasLrcBody) {
                runCatching { writeSidecarFile(track, path, buildLrcBody(track, lyrics), "lrc", LRC_MIME) }
                    .onFailure { e -> Log.w(TAG, ".lrc alongside .ttml failed for track $trackId", e) }
            }
            return@withContext
        }

        if (!hasLrcBody) fail("No lyrics body for track $trackId")
        writeSidecarFile(track, path, buildLrcBody(track, lyrics), "lrc", LRC_MIME)
    }

    /**
     * Explicit "Save with song file" action: always writes the plain `.lrc`, regardless of whether
     * `.ttml` also exists or whether this is a new/existing track.
     */
    suspend fun writeLrcSidecar(trackId: Long, lyrics: LyricsEntity): Unit = withContext(Dispatchers.IO) {
        refuseSpicy(trackId, lyrics)
        if (lyrics.syncedLrc.isNullOrBlank() && lyrics.plainText.isNullOrBlank()) {
            fail("No lyrics body for track $trackId")
        }
        val track = trackDao.getById(trackId) ?: fail("Track $trackId no longer exists")
        val path = track.filePath ?: fail("Track $trackId has no downloaded file")
        writeSidecarFile(track, path, buildLrcBody(track, lyrics), "lrc", LRC_MIME)
    }

    /** Deletes just the `.ttml` sidecar — used when the user switches to LRC-only. Best-effort/silent. */
    suspend fun deleteTtmlSidecar(trackId: Long): Unit = withContext(Dispatchers.IO) {
        val track = trackDao.getById(trackId) ?: return@withContext
        val path = track.filePath ?: return@withContext
        // Beside the user's own file a .ttml may be theirs: left alone.
        if (track.source == MusicSource.DEVICE) return@withContext
        runCatching { deleteSidecarFile(track, path, "ttml") }
            .onFailure { e -> Log.w(TAG, "Couldn't delete .ttml sidecar for track $trackId", e) }
    }

    /**
     * Deletes the files an older build wrote beside the song from a Spicy Lyrics row (its Terms §5), and only files
     * that are Stash's. The `.ttml` goes when it is [ttml] (the row's own, as it was written) or has the shape Stash
     * builds from a Spicy answer ([SpicyLyricsSource.BUILT_TTML_HEAD]); the `.lrc` goes when it carries Stash's own
     * `[by:Stash]` line. Any other `.ttml` or `.lrc` (the listener's own, another tool's) is left alone.
     */
    suspend fun deleteSidecars(trackId: Long, ttml: String?): Unit = withContext(Dispatchers.IO) {
        val track = trackDao.getById(trackId) ?: return@withContext
        val path = track.filePath ?: return@withContext
        val rowTtml = ttml?.trim()?.takeIf { it.isNotEmpty() }
        runCatching {
            deleteSidecarFile(track, path, "ttml") { text ->
                val file = text.trim()
                file == rowTtml || file.startsWith(SpicyLyricsSource.BUILT_TTML_HEAD)
            }
        }.onFailure { e -> Log.w(TAG, "Couldn't delete .ttml sidecar for track $trackId", e) }
        runCatching { deleteSidecarFile(track, path, "lrc") { it.contains(SongLyricsFiles.STASH_LRC_MARK) } }
            .onFailure { e -> Log.w(TAG, "Couldn't delete .lrc sidecar for track $trackId", e) }
    }

    private suspend fun writeSidecarFile(track: TrackEntity, path: String, body: String, ext: String, mime: String) {
        if (path.startsWith("content://")) writeSafSidecar(track, body, ext, mime)
        else writeFilesystemSidecar(path, body, ext)
    }

    /** [onlyIf], when given, is asked with the file's text: the file is deleted only when it answers true. */
    private suspend fun deleteSidecarFile(track: TrackEntity, path: String, ext: String, onlyIf: ((String) -> Boolean)? = null) {
        if (path.startsWith("content://")) deleteSafSidecar(track, ext, onlyIf)
        else deleteFilesystemSidecar(path, ext, onlyIf)
    }

    private fun deleteFilesystemSidecar(audioPath: String, ext: String, onlyIf: ((String) -> Boolean)? = null) {
        val audio = File(audioPath)
        val parent = audio.parentFile ?: return
        val file = File(parent, "${audio.nameWithoutExtension}.$ext").takeIf { it.exists() } ?: return
        if (onlyIf != null && !onlyIf(file.readText(Charsets.UTF_8))) return
        file.delete()
    }

    private suspend fun deleteSafSidecar(track: TrackEntity, ext: String, onlyIf: ((String) -> Boolean)? = null) {
        val (tree, segments, baseName) = resolveSafLocation(track) ?: return
        var cursor = tree
        for (segment in segments) {
            cursor = cursor.findFile(segment)?.takeIf { it.isDirectory } ?: return
        }
        val doc = cursor.findFile("$baseName.$ext") ?: return
        if (onlyIf != null) {
            val text = context.contentResolver.openInputStream(doc.uri)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (!onlyIf(text)) return
        }
        doc.delete()
    }

    /** Spicy Lyrics data is never written as a file (its Terms §5): every file write passes through here. */
    private fun refuseSpicy(trackId: Long, lyrics: LyricsEntity) {
        if (lyrics.source == SpicyLyricsSource.SOURCE_ID) fail("Spicy Lyrics data is never written as a file (track $trackId)")
    }

    private fun writeFilesystemSidecar(audioPath: String, body: String, ext: String) {
        val audio = File(audioPath)
        val parent = audio.parentFile ?: run {
            Log.w(TAG, "Cannot resolve parent directory for $audioPath; sidecar skipped")
            throw IOException("Cannot resolve parent directory for $audioPath")
        }
        File(parent, "${audio.nameWithoutExtension}.$ext").writeText(body, Charsets.UTF_8)
    }

    private suspend fun writeSafSidecar(track: TrackEntity, body: String, ext: String, mime: String) {
        val (tree, segments, baseName) = resolveSafLocation(track)
            ?: fail("Track ${track.id} has no SAF tree configured")
        var cursor = tree
        for (segment in segments) {
            cursor = findOrCreateDir(cursor, segment) ?: fail("Could not create directory '$segment'")
        }
        val filename = "$baseName.$ext"
        val existing = cursor.findFile(filename)
        // Never write over lyrics the user already keeps beside their own file.
        if (existing != null && track.source == MusicSource.DEVICE) {
            val text = context.contentResolver.openInputStream(existing.uri)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            if (text == null || SongLyricsFiles.STASH_LRC_MARK !in text) return
        }
        val target = existing ?: cursor.createFile(mime, filename) ?: run {
            Log.w(TAG, "Could not create SAF sidecar '$filename' under ${cursor.uri}")
            throw IOException("Could not create SAF sidecar $filename")
        }
        context.contentResolver.openOutputStream(target.uri, "wt")?.use { out ->
            out.write(body.toByteArray(Charsets.UTF_8))
        } ?: fail("Could not open SAF output stream for sidecar ${target.uri}")
    }

    private suspend fun resolveSafLocation(track: TrackEntity): Triple<DocumentFile, List<String>, String>? {
        val userFile = track.source == MusicSource.DEVICE
        val ownFolder = if (userFile) {
            scannedSongDao?.getFolders()
                ?.firstOrNull { track.filePath?.startsWith("${it.treeUri}/document/") == true }
                ?.let { Uri.parse(it.treeUri) }
                ?: return null
        } else {
            null
        }
        val treeUri: Uri = ownFolder ?: storagePreference.externalTreeUri.first() ?: run {
            Log.w(TAG, "Track ${track.id} has SAF filePath but no externalTreeUri persisted; sidecar skipped")
            return null
        }
        val tree = DocumentFile.fromTreeUri(context, treeUri) ?: run {
            Log.w(TAG, "DocumentFile.fromTreeUri returned null for $treeUri; sidecar skipped")
            return null
        }
        val beside = safLocationBesideAudio(treeUri, track.filePath)
        // A user's file has no library layout to fall back on: beside it or not at all.
        if (beside == null && userFile) return null
        val (segments, baseName) = beside ?: run {
            val layout = runCatching { storagePreference.libraryLayout.first() }.getOrDefault(LibraryLayout.DEFAULT)
            val playlistName = if (layout == LibraryLayout.PLAYLIST) {
                runCatching { trackDao.getFirstPlaylistNameForTrack(track.id) }.getOrNull()
            } else null
            val location = LibraryLayoutResolver.resolve(
                layout, artist = track.artist, album = track.album.takeIf { it.isNotBlank() },
                title = track.title, playlistName = playlistName,
            )
            location.segments to location.baseName
        }
        return Triple(tree, segments, baseName)
    }

    private fun safLocationBesideAudio(treeUri: Uri, docUriString: String?): Pair<List<String>, String>? {
        if (docUriString.isNullOrBlank() || !docUriString.startsWith("content://")) return null
        return try {
            val baseRel = DocumentsContract.getTreeDocumentId(treeUri).substringAfter(':', "")
            val docRel = DocumentsContract.getDocumentId(Uri.parse(docUriString)).substringAfter(':', "")
            if (!docRel.startsWith(baseRel, ignoreCase = true)) return null
            val parts = docRel.substring(baseRel.length).split('/').filter { it.isNotBlank() }
            if (parts.isEmpty()) null else parts.dropLast(1) to parts.last().substringBeforeLast('.')
        } catch (t: Throwable) {
            Log.d(TAG, "Sidecar location undecodable for $docUriString: ${t.message}")
            null
        }
    }

    private fun findOrCreateDir(parent: DocumentFile, name: String): DocumentFile? {
        parent.findFile(name)?.takeIf { it.isDirectory }?.let { return it }
        val created = parent.createDirectory(name)
        if (created == null) Log.w(TAG, "Could not create SAF dir '$name' under ${parent.uri}")
        return created
    }

    private fun buildLrcBody(track: TrackEntity, lyrics: LyricsEntity): String = buildString {
        appendLine("[ti:${track.title}]")
        appendLine("[ar:${track.albumArtist.ifBlank { track.artist }}]")
        if (track.album.isNotBlank()) appendLine("[al:${track.album}]")
        if (track.durationMs > 0) {
            val sec = (track.durationMs / 1000).toInt()
            appendLine("[length:${sec / 60}:%02d]".format(sec % 60))
        }
        appendLine(SongLyricsFiles.STASH_LRC_MARK)
        append(lyrics.syncedLrc?.takeUnless(String::isBlank) ?: lyrics.plainText.orEmpty())
    }

    private fun fail(message: String): Nothing = throw IOException(message).also { Log.w(TAG, message) }

    private companion object {
        private const val TAG = "LyricsSidecarWriter"
        private const val LRC_MIME = "application/x-lrc"
        private const val TTML_MIME = "application/x-ttml"
    }
}