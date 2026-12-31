package com.stash.core.ui.caratulas

import androidx.compose.animation.core.Animatable
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The shared source's answers for a background on the sweep's beat (the blend integration,
 * rama «Transiciones de carátulas 2»): the LIVE progress while the sweep runs — the box's own
 * animatable, so a reading draw scope follows the tween frame by frame — and, at rest, the END
 * the sweep landed on: full when it settled on the arriving cover, none when it retracted back
 * home. Never the raw 0 a resting box carries internally, so a background mid-hand-over can't
 * flash the track it just left in the frame or two before the surface beneath takes over.
 */
class CaratulasSweepSyncTest {

    @Test
    fun `while the sweep runs the blend reads the box's own live progress`() {
        val sync = CaratulasSweepSync()
        sync.progress = Animatable(0.25f)
        sync.arriving = "b"
        assertEquals(0.25f, sync.value, 1e-6f)
        assertEquals(0.25f, sync.blendProgress(settledKey = "a", target = "b"), 1e-6f)
    }

    @Test
    fun `at rest on the arriving cover the blend holds the landing`() {
        val sync = CaratulasSweepSync()
        // The box snaps its own progress back to 0 the moment it settles.
        sync.progress = Animatable(0f)
        sync.arriving = null
        assertEquals(1f, sync.blendProgress(settledKey = "b", target = "b"), 1e-6f)
    }

    @Test
    fun `a retract back home leaves the blend on the held page`() {
        val sync = CaratulasSweepSync()
        sync.progress = Animatable(0f)
        sync.arriving = null
        assertEquals(0f, sync.blendProgress(settledKey = "a", target = "b"), 1e-6f)
    }

    @Test
    fun `at rest without a settled key the blend stays on what it holds`() {
        val sync = CaratulasSweepSync()
        sync.arriving = null
        assertEquals(0f, sync.blendProgress(settledKey = null, target = "b"), 1e-6f)
    }

    @Test
    fun `an unbound sync answers nothing moving`() {
        val sync = CaratulasSweepSync()
        assertEquals(0f, sync.value, 0f)
        assertEquals(true, sync.forward)
        assertEquals(null, sync.arriving)
        assertEquals(0f, sync.blendProgress(settledKey = "b", target = "b"), 1e-6f)
    }
}
