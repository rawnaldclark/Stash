package com.stash.core.data.audio

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A song in a folder the listener picked reaches ffmpeg as a copy that is gone when ffmpeg is done. */
@RunWith(RobolectricTestRunner::class)
class PickedFolderFilesTest {
    private val cache = Files.createTempDirectory("picked").toFile()
    private val resolver = mockk<ContentResolver>()
    private val context = mockk<Context> {
        every { cacheDir } returns cache
        every { contentResolver } returns resolver
    }
    private val files = PickedFolderFiles(context)
    private val path = "content://com.android.externalstorage.documents/tree/a/document/song.flac"

    private fun holds(bytes: ByteArray, size: Long = bytes.size.toLong()) {
        every { resolver.openAssetFileDescriptor(Uri.parse(path), "r") } returns mockk<AssetFileDescriptor>(relaxed = true) {
            every { length } returns size
        }
        every { resolver.openInputStream(Uri.parse(path)) } answers { bytes.inputStream() }
    }

    @After fun tearDown() {
        cache.deleteRecursively()
    }

    @Test fun `the copy is the song, byte for byte, and gone afterwards`() = runTest {
        val song = ByteArray(300_000) { (it * 31).toByte() }
        holds(song)
        var copy: File? = null
        val read = files.withCopy(path) { copy = it; it.readBytes() }
        assertThat(read).isEqualTo(song)
        assertThat(copy!!.exists()).isFalse()
        assertThat(cache.listFiles()).isEmpty()
    }

    @Test fun `the copy is gone when reading it fails`() = runTest {
        holds(ByteArray(10))
        val failure = runCatching { files.withCopy<Unit>(path) { throw IllegalStateException("ffmpeg") } }
        assertThat(failure.exceptionOrNull()).hasMessageThat().isEqualTo("ffmpeg")
        assertThat(cache.listFiles()).isEmpty()
    }

    @Test fun `a song that is gone, or a folder Stash may not read, gives nothing and says so quietly`() = runTest {
        for (trouble in listOf(FileNotFoundException(), SecurityException(), IllegalArgumentException())) {
            every { resolver.openAssetFileDescriptor(any(), "r") } throws trouble
            assertThat(files.withCopy(path) { true }).isNull()
        }
        every { resolver.openAssetFileDescriptor(any(), "r") } returns null
        assertThat(files.withCopy(path) { true }).isNull()
        assertThat(cache.listFiles()).isEmpty()
    }

    @Test fun `a phone short of room is left alone`() = runTest {
        holds(ByteArray(10), size = Long.MAX_VALUE / 2)
        assertThat(files.withCopy(path) { true }).isNull()
    }

    @Test fun `a picked folder's path is known as text and as a file`() {
        assertThat(PickedFolderFiles.isIn(path)).isTrue()
        assertThat(PickedFolderFiles.isIn(File(path).path)).isTrue()
        assertThat(PickedFolderFiles.isIn("/data/user/0/com.stash.app/files/music/a.flac")).isFalse()
        assertThat(PickedFolderFiles.isIn(null)).isFalse()
    }
}
