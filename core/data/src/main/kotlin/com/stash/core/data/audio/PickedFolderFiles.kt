package com.stash.core.data.audio

import android.content.Context
import android.net.Uri
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Songs saved to a folder the listener picked (an SD card, a folder of theirs). Android names such a file
 * `content://…` and lets only this process open it, so ffmpeg, a process of its own, can't: it reads a copy, made in the
 * cache for as long as it reads and gone right after.
 */
@Singleton
class PickedFolderFiles @Inject constructor(@ApplicationContext private val context: Context) {

    /**
     * Hands a copy of the song at [path] to [use] and deletes it when that returns, throws or is cancelled. Null when
     * there is none to hand: the song is gone, the folder isn't Stash's to read any more, or the phone is short of room.
     */
    suspend fun <T : Any> withCopy(path: String, use: suspend (File) -> T): T? {
        val copy = File(context.cacheDir, COPY_NAME)
        try {
            if (!copyTo(copy, Uri.parse(path))) return null
            return use(copy)
        } finally {
            copy.delete()
        }
    }

    private suspend fun copyTo(copy: File, song: Uri): Boolean = withContext(Dispatchers.IO) {
        try {
            val size = context.contentResolver.openAssetFileDescriptor(song, "r")?.use { it.length } ?: return@withContext false
            if (context.cacheDir.usableSpace < size.coerceAtLeast(0L) + ROOM_LEFT) return@withContext false
            context.contentResolver.openInputStream(song)?.use { input ->
                copy.outputStream().use { out ->
                    val block = ByteArray(1 shl 16)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val got = input.read(block)
                        if (got < 0) break
                        out.write(block, 0, got)
                    }
                }
            } ?: return@withContext false
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "a song in a picked folder could not be read: ${e.javaClass.simpleName}")
            false
        } catch (e: SecurityException) {
            Log.w(TAG, "a picked folder may not be read any more")
            false
        } catch (e: IllegalArgumentException) {
            // A provider that doesn't know the file any more.
            false
        }
    }

    companion object {
        private const val TAG = "PickedFolderFiles"

        /** One at a time ([com.stash.core.data.sync.workers.LoudnessBackfillWorker]), so one name: a copy left by a killed run is written over. */
        private const val COPY_NAME = "picked_folder_song.tmp"

        /** What the copy must leave free on the phone. */
        private const val ROOM_LEFT = 200L * 1024 * 1024

        /** Whether [path] names a song in a picked folder. As a [File] it loses a slash, and still is one. */
        fun isIn(path: String?): Boolean = path?.startsWith("content:/") == true
    }
}
