package com.stash.core.ui.covers

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidPath
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.model.CoverTransition
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CoverGeometryTest {

    /** Nothing of [face] on the cover: clear, edge-on, or out of the window. */
    private fun gone(face: CoverFace) = face.alpha == 0f || abs(face.x) >= 1f || abs(face.y) >= 1f

    private fun still(face: CoverFace) =
        listOf(face.alpha - 1f, face.scale - 1f, face.x, face.y, face.turnX, face.turnY, face.blur).all { abs(it) < 1e-3f }

    private val patterns = CoverTransition.entries.filter { it.family == CoverTransition.Family.PATTERNS }

    @Test fun `every animation begins on the lower cover alone and ends on the upper one alone`() {
        (CoverTransition.entries - patterns.toSet()).forEach { type ->
            val (lower, upper) = CoverFace.pair(type, 0f)
            assertWithMessage("$type starts on the lower").that(still(lower)).isTrue()
            assertWithMessage("$type starts without the upper").that(gone(upper)).isTrue()
            assertWithMessage("$type ends on the upper").that(still(CoverFace.pair(type, 1f).second)).isTrue()
        }
    }

    @Test fun `something of a cover is there all the way`() {
        CoverTransition.entries.forEach { type ->
            for (i in 0..200) {
                val (lower, upper) = CoverFace.pair(type, i / 200f)
                // A card is edge-on for an instant: that is the one frame it can be both.
                if (type == CoverTransition.FLIP_SIDEWAYS || type == CoverTransition.FLIP_UP || type == CoverTransition.SPIN) continue
                assertWithMessage("$type at ${i / 200f}").that(gone(lower) && gone(upper)).isFalse()
            }
        }
    }

    @Test fun `pushed covers and the cube's sides stay edge to edge`() {
        for (i in 0..20) {
            val q = i / 20f
            listOf(CoverTransition.PUSH_SIDEWAYS, CoverTransition.PUSH_UP).forEach { type ->
                val (lower, upper) = CoverFace.pair(type, q)
                assertThat(upper.x - lower.x + upper.y - lower.y).isWithin(1e-4f).of(1f)
            }
        }
        val (left, right) = CoverFace.pair(CoverTransition.CUBE, 0.25f)
        // The edge they share: the lower one's right, the upper one's left. A right angle between them.
        assertThat(left.x + 1f).isWithin(1e-4f).of(right.x)
        assertThat(left.pivotX to right.pivotX).isEqualTo(1f to 0f)
        assertThat(right.turnY - left.turnY).isWithin(1e-3f).of(90f)
    }

    @Test fun `a card keeps turning the same way, and never shows a mirrored side`() {
        listOf(CoverTransition.FLIP_SIDEWAYS, CoverTransition.SPIN).forEach { type ->
            var side = 0
            var before = 0f
            for (i in 0..400) {
                val faces = CoverFace.pair(type, i / 400f).toList()
                assertThat(faces.count { it.alpha > 0f }).isAtMost(1)
                val up = faces.indexOfFirst { it.alpha > 0f }
                if (up < 0) continue
                assertThat(abs(faces[up].turnY)).isLessThan(90f)
                // Each side comes in from one edge and leaves by the other.
                if (up == side) assertWithMessage("$type at ${i / 400f}").that(faces[up].turnY).isAtMost(before)
                side = up
                before = faces[up].turnY
            }
        }
    }

    @Test fun `the windows open from nothing to the whole cover without gaps between them`() {
        val size = Size(1001f, 997f)
        patterns.forEach { type ->
            var before = 0
            for (i in 1..10) {
                val path = Path()
                coverWindows(type, i / 10f, size, path)
                val open = covered(path, size)
                assertWithMessage("$type at ${i / 10f}").that(open).isAtLeast(before)
                before = open
            }
            assertWithMessage("$type, open").that(before).isEqualTo(SAMPLES * SAMPLES)
        }
    }

    private fun covered(path: Path, size: Size): Int {
        val region = android.graphics.Region()
        region.setPath(path.asAndroidPath(), android.graphics.Region(0, 0, size.width.toInt(), size.height.toInt()))
        var n = 0
        for (x in 0 until SAMPLES) for (y in 0 until SAMPLES) {
            if (region.contains((x * (size.width - 1) / (SAMPLES - 1)).toInt(), (y * (size.height - 1) / (SAMPLES - 1)).toInt())) n++
        }
        return n
    }

    @Test fun `turned round halfway, it goes on from where it is`() {
        for (i in 0..10) {
            val t = i / 10f
            assertThat(1f - CoverSwapEasing.transform(1f - t)).isWithin(2e-3f).of(CoverSwapEasing.transform(t))
        }
    }

    @Test fun `the queue's places tell on from back`() {
        assertThat(goesOn(null, 3)).isTrue()
        assertThat(goesOn(3, 4)).isTrue()
        assertThat(goesOn(4, 3)).isFalse()
        assertThat(goesOn(1, 0)).isFalse()
        // The queue starting over, or another one.
        assertThat(goesOn(12, 0)).isTrue()
    }

    @Test fun `a stored name this version doesn't know is off`() {
        assertThat(CoverTransition.named("CUBE")).isEqualTo(CoverTransition.CUBE)
        assertThat(CoverTransition.named("WARP")).isNull()
        assertThat(CoverTransition.named(null)).isNull()
    }

    private companion object {
        const val SAMPLES = 101
    }
}
