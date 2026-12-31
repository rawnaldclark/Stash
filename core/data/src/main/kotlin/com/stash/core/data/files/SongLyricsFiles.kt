package com.stash.core.data.files

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.net.toUri
import com.stash.core.data.db.dao.LyricsDao
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The lyrics files Stash writes beside a downloaded song, `Song.lrc` and `Song.ttml` (data:lyrics'
 * LyricsSidecarWriter): they go when the song's own file goes. Removing a download used to leave them in the
 * music folder.
 *
 * Only files that are Stash's go. An `.lrc` carries its [STASH_LRC_MARK] line. A `.ttml` has no such line, so it
 * goes when it is the text stored for the song. Any other (the listener's own, another tool's) stays.
 */
@Singleton
class SongLyricsFiles @Inject constructor(
    @ApplicationContext private val context: Context,
    private val lyricsDao: LyricsDao,
    private val localFileOps: LocalFileOps,
) {

    /**
     * Deletes the lyrics files beside [audioPath], a plain path or a SAF document, whose song file was just deleted.
     * Does nothing while that file is still there (its delete failed), nor while another song by the same file name
     * sits beside it ("Song.flac" and "Song.opus" share one "Song.lrc"). Best-effort: a file it can't read stays.
     *
     * [ttmlMark] is [ttmlMarkOf] read earlier, for a song whose row, and its stored lyrics with it, is already gone.
     */
    suspend fun deleteBeside(trackId: Long, audioPath: String, ttmlMark: String? = null): Unit =
        withContext(Dispatchers.IO) {
            try {
                if (localFileOps.exists(audioPath)) return@withContext
                val lrc = beside(audioPath, "lrc")?.takeIf { textOf(it)?.contains(STASH_LRC_MARK) == true }
                val ttml = beside(audioPath, "ttml")?.takeIf { path ->
                    val text = textOf(path) ?: return@takeIf false
                    markOf(text) == (ttmlMark ?: ttmlMarkOf(trackId))
                }
                if (lrc == null && ttml == null) return@withContext
                if (AUDIO.any { localFileOps.exists(beside(audioPath, it)) }) return@withContext
                listOfNotNull(lrc, ttml).forEach { localFileOps.delete(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "the lyrics files of track $trackId stayed", e)
            }
        }

    /** What tells the word-timed lyrics stored for [trackId] from any other file, or null when it has none. */
    suspend fun ttmlMarkOf(trackId: Long): String? =
        lyricsDao.get(trackId)?.ttml?.takeUnless(String::isBlank)?.let(::markOf)

    private fun markOf(text: String): String = text.trim().let { "${it.length}:${it.hashCode()}" }

    /** The file named like [audioPath]'s song with [extension] instead of its own, or null when its name has none. */
    private fun beside(audioPath: String, extension: String): String? {
        if (!audioPath.startsWith("content://")) return renamed(audioPath, extension)
        val uri = audioPath.toUri()
        // Only a provider whose document ids are paths ("primary:Music/Song.flac") names a neighbour this way. The
        // writer finds a song's folder by the same rule.
        val id = renamed(DocumentsContract.getDocumentId(uri), extension) ?: return null
        val neighbour: Uri = if (DocumentsContract.isTreeUri(uri)) {
            DocumentsContract.buildDocumentUriUsingTree(uri, id)
        } else {
            DocumentsContract.buildDocumentUri(uri.authority, id)
        }
        return neighbour.toString()
    }

    private fun renamed(path: String, extension: String): String? {
        val dot = path.lastIndexOf('.')
        return if (dot > path.lastIndexOf('/')) path.substring(0, dot + 1) + extension else null
    }

    /** The text of the file at [path], or null when there is none or it can't be read. */
    private fun textOf(path: String): String? = runCatching {
        if (path.startsWith("content://")) {
            context.contentResolver.openInputStream(path.toUri())?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        } else {
            val plain = if (path.startsWith("file://")) path.toUri().path.orEmpty() else path
            File(plain).takeIf(File::isFile)?.readText(Charsets.UTF_8)
        }
    }.getOrNull()

    companion object {
        /** The line every `.lrc` Stash writes carries: how one of its own is told from the listener's. */
        const val STASH_LRC_MARK = "[by:Stash]"

        private const val TAG = "SongLyricsFiles"

        /** The song files Stash saves, by extension. */
        private val AUDIO = listOf("flac", "m4a", "opus", "mp3", "ogg", "webm", "aac", "wav")
    }
}
