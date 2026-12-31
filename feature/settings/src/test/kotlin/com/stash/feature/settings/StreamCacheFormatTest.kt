package com.stash.feature.settings

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.prefs.StreamCacheLimitPreference
import org.junit.Test
import java.util.Locale

class StreamCacheFormatTest {
    private val mb = 1024L * 1024
    private val us = Locale.US

    @Test fun `sizes read as MB under a GB and GB above`() {
        assertThat(formatCacheSize(0, us)).isEqualTo("0 MB")
        assertThat(formatCacheSize(412 * mb, us)).isEqualTo("412 MB")
        assertThat(formatCacheSize(1536 * mb, us)).isEqualTo("1.5 GB")
        assertThat(formatCacheSize(1024 * mb, us)).isEqualTo("1 GB")
        assertThat(formatCacheSize(10240 * mb, us)).isEqualTo("10 GB")
    }

    @Test fun `every slider stop has a label and a song estimate`() {
        assertThat(StreamCacheLimitPreference.STOPS_MB.map { stopLabel(it, us) })
            .containsExactly("250 MB", "500 MB", "1 GB", "2 GB", "5 GB", "10 GB").inOrder()
        assertThat(StreamCacheLimitPreference.STOPS_MB.map(::songsRoom))
            .containsExactly(50, 100, 210, 420, 1000, 2100).inOrder()
    }

    @Test fun `the default is 500 MB and an unknown stored value falls back to it`() {
        assertThat(StreamCacheLimitPreference.toBytes(null)).isEqualTo(500 * mb)
        assertThat(StreamCacheLimitPreference.toBytes(777)).isEqualTo(500 * mb)
        assertThat(StreamCacheLimitPreference.toBytes(2048)).isEqualTo(2048 * mb)
        assertThat(stopIndex(500)).isEqualTo(1)
        assertThat(stopIndex(12345)).isEqualTo(1)
    }

    /**
     * As Material's slider works a stop out: the thumb's place in pixels on a track [width] px wide, and back to a value.
     * At 888 px the stops 1, 2 and 4 come as 0.99999994, 1.9999999 and 3.9999998.
     */
    private fun sliderValue(stop: Int, width: Int, thumb: Float = 11f): Float {
        val last = StreamCacheLimitPreference.STOPS_MB.lastIndex
        val (from, to) = thumb / 2 to width - thumb / 2
        fun lerp(a: Float, b: Float, t: Float) = (1 - t) * a + t * b
        val pixels = lerp(from, to, stop.toFloat() / last)
        return lerp(0f, last.toFloat(), (pixels - from) / (to - from))
    }

    @Test fun `every stop can be picked, however wide the slider is`() {
        assertThat(sliderValue(stop = 2, width = 888)).isLessThan(2f) // the case that failed
        for (width in 400..1_400) {
            assertThat(StreamCacheLimitPreference.STOPS_MB.indices.map { stopAt(sliderValue(it, width)) })
                .isEqualTo(StreamCacheLimitPreference.STOPS_MB)
        }
    }

    @Test fun `search finds the cache setting by cache, storage and data`() {
        val index = settingsSearchIndex { id -> if (id == R.string.settings_cache_limit_title) "Song cache limit" else "zz$id" }
        fun found(q: String) = searchSettings(q, index) { "Library & Storage" }.map { it.title }
        assertThat(found("cache")).contains("Song cache limit")
        assertThat(found("clear cache")).contains("Song cache limit")
        assertThat(found("offline")).contains("Song cache limit")
        assertThat(found("data")).contains("Song cache limit")
    }
}
