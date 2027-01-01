package com.stash.core.media.streaming

import android.os.Bundle
import androidx.media3.common.MediaItem
import com.google.common.truth.Truth.assertThat
import com.stash.core.model.StatedLevel
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** An item that is a stream's own address says how loud that stream's service says it is, and nothing of an earlier one's. */
@RunWith(RobolectricTestRunner::class)
class StreamStampLevelTest {
    private fun stream(level: StatedLevel?) = StreamUrl("https://cdn/a", expiresAtMs = 0, origin = "youtube", level = level)

    @Test fun `it is read back as it was written`() {
        for (level in listOf(StatedLevel(-8.7f), StatedLevel(-8.3f, peakDbfs = -0.1f), StatedLevel(-14f, peakDbfs = 0f))) {
            val item = StreamStamp.of(MediaItem.Builder().setMediaId("1").build(), stream(level))
            assertThat(StreamStamp.levelOn(item.mediaMetadata.extras)).isEqualTo(level)
        }
    }

    @Test fun `a stream that says nothing leaves nothing of the last one's word`() {
        val extras = StreamStamp.onto(Bundle(), stream(StatedLevel(-8.3f, peakDbfs = -0.1f)))
        StreamStamp.onto(extras, stream(StatedLevel(-9f)))
        assertThat(StreamStamp.levelOn(extras)).isEqualTo(StatedLevel(-9f))
        StreamStamp.onto(extras, stream(null))
        assertThat(StreamStamp.levelOn(extras)).isNull()
        assertThat(StreamStamp.levelOn(null)).isNull()
    }

    @Test fun `a slot put back to be found again drops it with the rest`() {
        val extras = StreamStamp.onto(Bundle(), stream(StatedLevel(-8.3f, peakDbfs = -0.1f)))
        StreamStamp.KEYS.forEach(extras::remove)
        assertThat(StreamStamp.levelOn(extras)).isNull()
        assertThat(extras.isEmpty).isTrue()
    }
}
