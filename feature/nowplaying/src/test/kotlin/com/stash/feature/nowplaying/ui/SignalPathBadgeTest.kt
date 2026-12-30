package com.stash.feature.nowplaying.ui

import android.content.res.Resources
import com.stash.core.media.output.SignalQuality
import com.stash.core.media.output.SignalVerdict
import com.stash.feature.nowplaying.ui.SignalPathBadge.badge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The word the live verdict adds to the end of the Now Playing quality line.
 * Resampling is told only inside the signal-path sheet, so it adds nothing here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SignalPathBadgeTest {

    private val resources: Resources by lazy { RuntimeEnvironment.getApplication().resources }

    private fun verdict(quality: SignalQuality, headline: String) = SignalVerdict(quality, headline, emptyList())

    @Test fun `resampled adds no badge to the quality line`() {
        assertNull(verdict(SignalQuality.RESAMPLED, "Resampled to 48 kHz by Android").badge(resources))
    }

    @Test fun `bit-perfect and hi-res keep their badges`() {
        assertEquals("Bit-perfect", verdict(SignalQuality.BIT_PERFECT, "Bit-perfect").badge(resources))
        assertEquals("Hi-Res", verdict(SignalQuality.LOSSLESS, "Hi-Res, not resampled").badge(resources))
    }

    @Test fun `plain lossless, enhanced and lossy add nothing`() {
        assertNull(verdict(SignalQuality.LOSSLESS, "Lossless, not resampled").badge(resources))
        assertNull(verdict(SignalQuality.ENHANCED, "Lossless + your EQ").badge(resources))
        assertNull(verdict(SignalQuality.LOSSY, "Lossy source").badge(resources))
    }
}
