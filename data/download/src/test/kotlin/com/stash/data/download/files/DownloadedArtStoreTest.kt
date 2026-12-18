package com.stash.data.download.files

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** #928: where downloaded and imported songs' covers are kept for good. */
class DownloadedArtStoreTest {

    @get:Rule val tmp = TemporaryFolder()

    private val store by lazy { DownloadedArtStore(File(tmp.root, DownloadedArtStore.DIR_NAME)) }

    @Test fun `a cover is saved whole under a name of its content, and its path returned`() {
        val bytes = ByteArray(5000) { it.toByte() }

        val path = store.save(bytes)!!

        val file = File(path)
        assertThat(file.isAbsolute).isTrue()
        assertThat(file.parentFile).isEqualTo(store.dir)
        assertThat(file.name).matches("art_[0-9a-f]{40}\\.jpg")
        assertThat(file.readBytes()).isEqualTo(bytes)
        // Written beside and moved into place: nothing else left behind.
        assertThat(store.dir.list()!!.toList()).containsExactly(file.name)
    }

    @Test fun `the songs of one album share one file`() {
        val first = store.save(byteArrayOf(1, 2, 3))
        val second = store.save(byteArrayOf(1, 2, 3))
        val other = store.save(byteArrayOf(4, 5, 6))

        assertThat(second).isEqualTo(first)
        assertThat(other).isNotEqualTo(first)
        assertThat(store.dir.list()!!.toList()).hasSize(2)
    }

    /** The start's sweep spares a file written in the last hour: a reused one is new again for it. */
    @Test fun `a reused file is made new again`() {
        val path = store.save(byteArrayOf(1, 2, 3))!!
        val old = System.currentTimeMillis() - 2 * 60 * 60 * 1000L
        File(path).setLastModified(old)

        assertThat(store.save(byteArrayOf(1, 2, 3))).isEqualTo(path)

        assertThat(File(path).lastModified()).isGreaterThan(old + 60 * 60 * 1000L)
    }

    @Test fun `a file cut short is written again`() {
        val bytes = ByteArray(3000) { 7 }
        val path = store.save(bytes)!!
        File(path).writeBytes(bytes.copyOf(100))

        assertThat(store.save(bytes)).isEqualTo(path)
        assertThat(File(path).readBytes()).isEqualTo(bytes)
    }

    @Test fun `nothing to save, or nowhere to save it, is no cover`() {
        assertThat(store.save(ByteArray(0))).isNull()

        val blocked = DownloadedArtStore(tmp.newFile("not_a_folder"))
        assertThat(blocked.save(byteArrayOf(1))).isNull()
    }
}
