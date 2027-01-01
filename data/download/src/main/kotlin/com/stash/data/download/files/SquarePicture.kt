package com.stash.data.download.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pictures cut to a cover's square, their middle kept, at most [AlbumArtCache.EMBED_PX] a side. A photo is turned the way it
 * was taken (its EXIF), from Android 9 on.
 */
@Singleton
open class SquarePicture @Inject constructor(@ApplicationContext private val context: Context) {

    /** The picture at [uri] in a file in `cacheDir`, or null when it can't be read. The one before it goes. */
    open suspend fun fromPhone(uri: Uri): File? = quietly {
        val bitmap = if (Build.VERSION.SDK_INT >= 28) {
            decode(ImageDecoder.createSource(context.contentResolver, uri))
        } else {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }?.let(::decodeOld)
        } ?: return@quietly null
        val dir = File(context.cacheDir, "edit_cover").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        // A name of its own each time, or the sheet would go on showing the picture before it.
        File(dir, "${UUID.randomUUID()}.jpg").apply { writeBytes(jpeg(bitmap)) }
    }

    /** [bytes] as a square JPEG: as they are when they are one already, or null when they aren't a picture. */
    open suspend fun square(bytes: ByteArray): ByteArray? = quietly {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
        if (size.outWidth <= 0 || size.outHeight <= 0) return@quietly null
        if (abs(size.outWidth - size.outHeight) <= 2 && size.outWidth <= AlbumArtCache.EMBED_PX && size.outMimeType == "image/jpeg") return@quietly bytes
        val bitmap = if (Build.VERSION.SDK_INT >= 28) decode(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) else decodeOld(bytes)
        bitmap?.let(::jpeg)
    }

    @RequiresApi(28)
    private fun decode(source: ImageDecoder.Source): Bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val (width, height) = info.size.width to info.size.height
        val side = minOf(width, height, AlbumArtCache.EMBED_PX)
        val scale = side.toDouble() / minOf(width, height)
        val scaledWidth = (width * scale).roundToInt().coerceAtLeast(side)
        val scaledHeight = (height * scale).roundToInt().coerceAtLeast(side)
        decoder.setTargetSize(scaledWidth, scaledHeight)
        val left = (scaledWidth - side) / 2
        val top = (scaledHeight - side) / 2
        decoder.crop = Rect(left, top, left + side, top + side)
    }

    /** Before Android 9. */
    private fun decodeOld(bytes: ByteArray): Bitmap? {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
        val short = minOf(size.outWidth, size.outHeight)
        if (short <= 0) return null
        val sample = EmbedArtScaler.sampleSizeFor(short, AlbumArtCache.EMBED_PX)
        val whole = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val side = minOf(whole.width, whole.height)
        val cut = Bitmap.createBitmap(whole, (whole.width - side) / 2, (whole.height - side) / 2, side, side)
        val to = minOf(side, AlbumArtCache.EMBED_PX)
        return if (to == side) cut else Bitmap.createScaledBitmap(cut, to, to, true)
    }

    private fun jpeg(bitmap: Bitmap): ByteArray = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()

    private suspend fun <T> quietly(work: () -> T?): T? = withContext(Dispatchers.IO) {
        try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("SquarePicture", "a picture couldn't be read: ${e.javaClass.simpleName}: ${e.message}")
            null
        } catch (e: OutOfMemoryError) {
            Log.w("SquarePicture", "a picture is too big for this phone's memory")
            null
        }
    }
}
