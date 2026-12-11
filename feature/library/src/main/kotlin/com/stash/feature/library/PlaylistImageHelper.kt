package com.stash.feature.library

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.stash.core.data.db.PlaylistCoverFiles
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PlaylistImageHelper @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    /**
     * Saves the picked image as a 512x512 JPEG and returns a file:// URI
     * with a cache-busting query param for Coil.
     */
    fun savePlaylistCoverImage(playlistId: Long, imageUri: Uri): String? {
        return try {
            val inputStream = context.contentResolver.openInputStream(imageUri) ?: return null
            val original = BitmapFactory.decodeStream(inputStream)
            inputStream.close()

            // Center-crop to square
            val size = minOf(original.width, original.height)
            val x = (original.width - size) / 2
            val y = (original.height - size) / 2
            val cropped = Bitmap.createBitmap(original, x, y, size, size)

            // Scale to 512x512
            val scaled = Bitmap.createScaledBitmap(cropped, 512, 512, true)
            if (cropped !== original) original.recycle()
            if (scaled !== cropped) cropped.recycle()

            // Save to app-internal storage
            // A file of its own: never over the one the cover shows now (the web-account mirror may be reading or swapping it),
            // and the old one goes when the cover changes (MusicRepository.updatePlaylistArtUrl).
            val dir = java.io.File(context.filesDir, PlaylistCoverFiles.DIR)
            dir.mkdirs()
            val file = java.io.File(dir, PlaylistCoverFiles.uniqueName(playlistId))
            val tmp = java.io.File(dir, "${file.name}.tmp")
            try {
                java.io.FileOutputStream(tmp).use { out ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
                    out.fd.sync()
                }
                java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } finally {
                tmp.delete()
            }
            scaled.recycle()

            // Return file:// URI with cache-busting timestamp
            "file://${file.absolutePath}?v=${System.currentTimeMillis()}"
        } catch (e: Exception) {
            null
        }
    }

    /** Deletes every cover image file of a playlist (it is being deleted). */
    fun deletePlaylistCoverFile(playlistId: Long) {
        PlaylistCoverFiles.deleteAllFor(java.io.File(context.filesDir, PlaylistCoverFiles.DIR), playlistId)
    }
}
