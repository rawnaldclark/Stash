package com.stash.data.download.files

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DownloadedCoverStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun store() = DownloadedCoverStore(File(tmp.root, "downloaded_art"))

    @Test
    fun `nothing to save is null, so the row stays untouched`() {
        assertThat(store().save(null)).isNull()
        assertThat(store().save(ByteArray(0))).isNull()
    }

    @Test
    fun `a cover is saved whole under a name of its content and shared`() {
        val store = store()
        val bytes = ByteArray(1000) { it.toByte() }
        val a = store.save(bytes)
        val b = store.save(bytes)
        assertThat(a).isNotNull()
        assertThat(a).isEqualTo(b)
        assertThat(File(a!!).readBytes()).isEqualTo(bytes)
        assertThat(a).startsWith(store.dir.absolutePath)
        assertThat(store.dir.list()!!.filterNot { it.endsWith(".tmp") }).hasSize(1)
    }

    @Test
    fun `two different covers get different files`() {
        val store = store()
        val a = store.save(ByteArray(100) { 1 })
        val b = store.save(ByteArray(100) { 2 })
        assertThat(a).isNotEqualTo(b)
    }

    @Test
    fun `a half-written file from an older build is rewritten`() {
        val store = store()
        val bytes = ByteArray(1000) { it.toByte() }
        val path = store.save(bytes)!!
        File(path).writeBytes(bytes.copyOf(10))
        assertThat(store.save(bytes)).isEqualTo(path)
        assertThat(File(path).readBytes()).isEqualTo(bytes)
    }

    @Test
    fun `a failed write is null, so the row stays as it was`() {
        val blocker = File(tmp.root, "downloaded_art").apply { writeText("a file where the directory should be") }
        assertThat(DownloadedCoverStore(blocker).save(ByteArray(10) { 1 })).isNull()
    }

    @Test
    fun `no temp file is left behind`() {
        val store = store()
        store.save(ByteArray(10) { 1 })
        assertThat(store.dir.list()!!.none { it.endsWith(".tmp") }).isTrue()
    }

    @Test
    fun `a cover is never evicted, however big the folder gets`() {
        val store = store()
        // Well past any plausible budget — a long library's worth of covers.
        val saved = (0 until 200).map { store.save(ByteArray(1000) { it.toByte() }) }
        assertThat(saved.filterNotNull()).hasSize(200)
        assertThat(saved.filterNotNull().map { File(it) }.all { it.exists() }).isTrue()
    }

    @Test
    fun `a dead process's stale temp file is swept by the next write`() {
        val store = store()
        store.dir.mkdirs()
        val stale = File(store.dir, "${DownloadedCoverStore.PREFIX}deadbeef.tmp")
            .apply { writeText("x"); setLastModified(System.currentTimeMillis() - DownloadedCoverStore.TMP_AGE_MS - 1000) }
        // A save that writes (new content) is the sweep's checkpoint.
        store.save(ByteArray(10) { 1 })
        assertThat(stale.exists()).isFalse()
    }

    @Test
    fun `a young temp file is left alone, it may be a write in flight`() {
        val store = store()
        store.dir.mkdirs()
        val young = File(store.dir, "${DownloadedCoverStore.PREFIX}livebeef.tmp")
            .apply { writeText("x") }
        store.save(ByteArray(10) { 2 })
        assertThat(young.exists()).isTrue()
    }
}
