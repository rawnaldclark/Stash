package com.stash.core.media.streaming

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.SimpleCache
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

/** The song cache's evictor: it keeps to its limit, and a lowered limit evicts the songs played longest ago at once. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
class AdjustableCacheEvictorTest {

    private lateinit var dir: File
    private lateinit var evictor: AdjustableCacheEvictor
    private lateinit var cache: SimpleCache

    @Before fun setUp() {
        dir = Files.createTempDirectory("stream-cache-test").toFile()
        evictor = AdjustableCacheEvictor(10_000)
        cache = SimpleCache(dir, evictor)
    }

    @After fun tearDown() {
        cache.release()
        dir.deleteRecursively()
    }

    private fun put(key: String, bytes: Int) {
        // The writer's protocol: lock the hole, write the file, commit it, release the hole.
        val hole = cache.startReadWriteNonBlocking(key, 0, bytes.toLong())!!
        val file = cache.startFile(key, 0, bytes.toLong())
        file.writeBytes(ByteArray(bytes))
        cache.commitFile(file, bytes.toLong())
        cache.releaseHoleSpan(hole)
        // Spans are ordered by their last-touch time; keep each song's apart.
        Thread.sleep(5)
    }

    @Test fun `songs under the limit all stay`() {
        listOf("a", "b", "c").forEach { put(it, 1_000) }
        assertThat(cache.cacheSpace).isEqualTo(3_000)
        assertThat(cache.keys).containsExactly("a", "b", "c")
    }

    @Test fun `adding past the limit evicts the song played longest ago`() {
        evictor.setMaxBytes(cache, 2_500)
        put("a", 1_000)
        put("b", 1_000)
        put("c", 1_000)
        assertThat(cache.keys).containsExactly("b", "c")
        assertThat(cache.cacheSpace).isEqualTo(2_000)
    }

    @Test fun `lowering the limit evicts straight away, oldest first`() {
        listOf("a", "b", "c", "d").forEach { put(it, 1_000) }
        evictor.setMaxBytes(cache, 2_500)
        assertThat(cache.keys).containsExactly("c", "d")
        assertThat(cache.cacheSpace).isAtMost(2_500)
        assertThat(evictor.maxBytes).isEqualTo(2_500)
    }

    @Test fun `a song played again is kept over one played less lately`() {
        listOf("a", "b", "c").forEach { put(it, 1_000) }
        // Reading "a" touches its span.
        assertThat(cache.startReadWriteNonBlocking("a", 0, 1_000)!!.isCached).isTrue()
        Thread.sleep(5)
        evictor.setMaxBytes(cache, 2_500)
        assertThat(cache.keys).containsExactly("a", "c")
    }

    @Test fun `raising the limit evicts nothing and lets the cache grow`() {
        listOf("a", "b").forEach { put(it, 1_000) }
        evictor.setMaxBytes(cache, 1_500)
        assertThat(cache.keys).containsExactly("b")
        evictor.setMaxBytes(cache, 10_000)
        put("c", 1_000)
        put("d", 1_000)
        assertThat(cache.keys).containsExactly("b", "c", "d")
    }

    @Test fun `removing every resource empties the cache`() {
        listOf("a", "b").forEach { put(it, 1_000) }
        cache.keys.toList().forEach(cache::removeResource)
        assertThat(cache.cacheSpace).isEqualTo(0)
        // And it keeps working afterwards.
        put("c", 1_000)
        assertThat(cache.keys).containsExactly("c")
    }
}
