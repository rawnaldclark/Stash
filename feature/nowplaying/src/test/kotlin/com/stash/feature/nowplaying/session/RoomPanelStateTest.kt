package com.stash.feature.nowplaying.session

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.TestScope
import org.junit.Test

/**
 * Where the pull-up room's panel is ([RoomPanelState]): what a finger does to it and where a release sends it.
 * With animations off the panel goes to its end at once, so nothing here waits on a frame or a clock.
 */
class RoomPanelStateTest {

    /** A panel that travels 400 px between the peek and the open room, on a screen of density 2 (200 dp). */
    private fun panel() = RoomPanelState(TestScope()).apply {
        reducedMotion = true
        density = 2f
        travelPx = 400f
        restTopPx = 1_600f
    }

    @Test fun `it starts closed, at the peek`() {
        val panel = panel()
        assertThat(panel.fraction).isEqualTo(0f)
        assertThat(panel.isOpen).isFalse()
        assertThat(panel.raised).isFalse()
        assertThat(panel.topPx).isEqualTo(1_600f)
    }

    @Test fun `open, close and toggle go to the ends`() {
        val panel = panel()
        panel.open()
        assertThat(panel.fraction).isEqualTo(1f)
        assertThat(panel.raised).isTrue()
        // The reactions rise from above the room's top edge, which is 400 px higher now.
        assertThat(panel.topPx).isEqualTo(1_200f)
        panel.toggle()
        assertThat(panel.fraction).isEqualTo(0f)
        assertThat(panel.raised).isFalse()
        panel.toggle()
        assertThat(panel.isOpen).isTrue()
        panel.close()
        assertThat(panel.isOpen).isFalse()
    }

    @Test fun `a finger moves the panel by its own distance and no further than the ends`() {
        val panel = panel()
        // Up 100 px of 400: a quarter of the way, and the room is raised from the first pixel.
        assertThat(panel.dragBy(-100f)).isEqualTo(-100f)
        assertThat(panel.fraction).isEqualTo(0.25f)
        assertThat(panel.raised).isTrue()
        assertThat(panel.isOpen).isFalse()
        // Past the top: it takes only what is left, so a list inside gets the rest to scroll with.
        assertThat(panel.dragBy(-500f)).isEqualTo(-300f)
        assertThat(panel.fraction).isEqualTo(1f)
        assertThat(panel.dragBy(-50f)).isEqualTo(0f)
        // And back down, past the peek.
        assertThat(panel.dragBy(1_000f)).isEqualTo(400f)
        assertThat(panel.fraction).isEqualTo(0f)
    }

    @Test fun `a slow release goes to the nearer end`() {
        val panel = panel()
        panel.dragBy(-240f) // 60 % up
        panel.release(velocityDownPxS = 0f)
        assertThat(panel.fraction).isEqualTo(1f)
        assertThat(panel.isOpen).isTrue()

        panel.dragBy(260f) // 35 % up
        panel.release(velocityDownPxS = 100f)
        assertThat(panel.fraction).isEqualTo(0f)
        assertThat(panel.isOpen).isFalse()
    }

    @Test fun `a fling goes its own way, measured in dp`() {
        val panel = panel()
        panel.dragBy(-40f) // barely up
        // 1200 px/s up is 600 dp/s here: over the fling line.
        panel.release(velocityDownPxS = -1_200f)
        assertThat(panel.isOpen).isTrue()

        panel.dragBy(40f) // barely down
        panel.release(velocityDownPxS = 1_200f)
        assertThat(panel.isOpen).isFalse()

        // 800 px/s is 400 dp/s: not a fling, so the nearer end.
        panel.dragBy(-40f)
        panel.release(velocityDownPxS = -800f)
        assertThat(panel.isOpen).isFalse()
        assertThat(panel.fraction).isEqualTo(0f)
    }

    @Test fun `an open room pulled all the way down stays raised until the finger lifts, then is closed`() {
        val panel = panel()
        panel.open()
        panel.dragBy(400f)
        // Still the finger's: the room's body and the dimmed player stay until the release says where it goes.
        assertThat(panel.fraction).isEqualTo(0f)
        assertThat(panel.raised).isTrue()
        panel.release(velocityDownPxS = 0f)
        assertThat(panel.isOpen).isFalse()
        assertThat(panel.raised).isFalse()
    }

    @Test fun `reset closes it at once, wherever it was`() {
        val panel = panel()
        panel.open()
        panel.dragBy(100f)
        panel.reset()
        assertThat(panel.fraction).isEqualTo(0f)
        assertThat(panel.isOpen).isFalse()
        assertThat(panel.raised).isFalse()
    }

    @Test fun `a panel with nowhere to travel never divides by nothing`() {
        val panel = panel().apply { travelPx = 0f }
        assertThat(panel.travelPx).isEqualTo(1f)
        panel.dragBy(-10f)
        assertThat(panel.fraction).isEqualTo(1f)
    }
}
