package com.stash.core.ui.theme

import android.app.Application
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import androidx.compose.runtime.Composable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.width
import androidx.compose.ui.unit.height
import androidx.compose.foundation.layout.height as heightOf
import com.stash.core.ui.components.buttons.Button
import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.buttons.TextButton
import com.stash.core.ui.components.motion.pressScale
import com.stash.core.ui.components.tvChipRing
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.core.ui.components.tvSeenRing

/** The ring a TV draws on anything clicked, read from its pixels: a plain click has none of its own. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvHighlightTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var primary by mutableStateOf(Color.Red)

    private fun show(tv: Boolean, ring: Modifier = Modifier) {
        showOn(tv) {
            Column(Modifier.padding(10.dp)) {
                listOf("row", "other").forEach {
                    Box(Modifier.testTag(it).then(ring).size(200.dp, 90.dp).background(Color.Gray).clickable { })
                }
            }
        }
    }

    private fun showOn(tv: Boolean, content: @Composable () -> Unit) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, tv)
        lateinit var input: InputModeManager
        rule.setContent {
            input = LocalInputModeManager.current
            StashTheme(darkTheme = true) {
                MaterialTheme(colorScheme = MaterialTheme.colorScheme.copy(primary = primary)) {
                    TvHighlight(content)
                }
            }
        }
        rule.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
        rule.onNodeWithTag("row").performSemanticsAction(SemanticsActions.RequestFocus)
    }

    /** The colour in the middle of [tag]'s left edge, [inside] it: where a row's ring runs. */
    private fun edge(tag: String, inside: Float = TvRowInset.value + 1.5f): Int = pixel(tag) { b -> inside to b.height.value / 2 }

    /** The colour at a place in [tag], in dp from its top left corner. */
    private fun pixel(tag: String, at: (DpRect) -> Pair<Float, Float>): Int {
        rule.waitForIdle()
        val b = rule.onNodeWithTag(tag).getBoundsInRoot()
        val d = rule.density.density
        var pixel = 0
        rule.runOnUiThread {
            val view = rule.activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bmp))
            val (x, y) = at(b)
            pixel = bmp.getPixel(((b.left.value + x) * d).toInt(), ((b.top.value + y) * d).toInt())
        }
        return pixel
    }

    @Test
    fun `what has the highlight has a ring on a TV, and nothing else does`() {
        show(tv = true)
        assertEquals(Color.Red.toArgb(), edge("row"))
        assertEquals(Color.Gray.toArgb(), edge("other"))
    }

    @Test
    fun `the ring stays, in the new colour, when the next song's colours come in`() {
        show(tv = true)
        edge("row")
        primary = Color.Green
        assertEquals(Color.Green.toArgb(), edge("row"))
    }

    @Test
    fun `a ring round something leaves its own edge alone`() {
        show(tv = true, ring = Modifier.tvFocusRingAround())
        assertEquals(Color.Red.toArgb(), edge("row", inside = 1.5f - TvRingRoom.value))
        assertEquals(Color.Gray.toArgb(), edge("row"))
    }

    @Test
    fun `a card's round corner doesn't cut the ring of the row in it`() {
        showOn(tv = true) {
            Column(Modifier.padding(10.dp).clip(RoundedCornerShape(16.dp)).background(Color.Gray)) {
                Box(Modifier.testTag("row").tvFocusRing().size(300.dp, 56.dp).clickable { })
            }
        }
        // Where the ring turns the corner: its own is 14 dp round, 3 dp in, and 3 dp thick.
        assertEquals(Color.Red.toArgb(), pixel("row") { 8.2f to 8.2f })
        assertEquals(Color.Red.toArgb(), edge("row"))
    }

    @Test
    fun `a chip's ring is on the chip, not round the taller box it's touched in`() {
        showOn(tv = true) {
            FilterChip(selected = false, onClick = { }, label = { Text("Songs") }, modifier = Modifier.testTag("row").tvChipRing())
        }
        val top = rule.onNodeWithTag("row").getBoundsInRoot().height.value / 2 - 16f
        assertEquals(Color.Red.toArgb(), pixel("row") { b -> b.width.value / 2 to top + 1.5f })
        if (top > 4f) assertNotEquals(Color.Red.toArgb(), pixel("row") { b -> b.width.value / 2 to 1.5f })
    }

    @Test
    fun `a ring round a card isn't covered by the card beside it`() {
        showOn(tv = true) {
            Row(Modifier.padding(10.dp)) {
                Box(Modifier.testTag("row").tvFocusRingAround().size(100.dp, 90.dp).background(Color.Gray).clickable { })
                Box(Modifier.size(100.dp, 90.dp).background(Color.Blue))
            }
        }
        assertEquals(Color.Red.toArgb(), pixel("row") { b -> b.width.value + TvRingRoom.value - 1.5f to b.height.value / 2 })
    }

    @Test
    fun `nothing of a chosen one's fill or border is left along its ring`() {
        val shape = RoundedCornerShape(8.dp)
        showOn(tv = true) {
            Box(Modifier.background(Color.Black).padding(10.dp)) {
                Box(
                    Modifier.testTag("row").tvFocusRing(shape).clip(shape).background(Color.Blue).border(1.5.dp, Color.Blue, shape)
                        .size(120.dp, 40.dp).clickable { },
                )
            }
        }
        // The corner, from outside it to where the ring ends: red on black, with no blue in it.
        for (x in -4..5) for (y in -4..5) {
            val at = pixel("row") { x / 2f to y / 2f }
            assertEquals("at $x, $y: ${Integer.toHexString(at)}", 0, at and 0xFF)
        }
        assertEquals(Color.Red.toArgb(), edge("row", inside = 1.5f))
        assertEquals(Color.Blue.toArgb(), edge("row", inside = 8f))
    }

    @Test
    fun `a Material card with its own click has the ring in its shape`() {
        showOn(tv = true) {
            Surface(onClick = { }, shape = RoundedCornerShape(16.dp), color = Color.Gray, modifier = Modifier.testTag("row").tvFocusRing(RoundedCornerShape(16.dp))) {
                Box(Modifier.size(200.dp, 90.dp))
            }
        }
        assertEquals(Color.Red.toArgb(), edge("row", inside = 1.5f))
    }

    @Test
    @Config(qualifiers = "w960dp-h540dp-xhdpi")
    fun `the mini player's wide bar keeps inside its margins as it grows, ring and all`() {
        val source = MutableInteractionSource()
        showOn(tv = true) {
            Box(Modifier.fillMaxWidth().background(Color.Black).padding(8.dp)) {
                Box(
                    Modifier.fillMaxWidth().pressScale(source, ringOnIt = RoundedCornerShape(12.dp)).testTag("row").heightOf(60.dp).background(Color.Gray)
                        .clickable(interactionSource = source, indication = null) { },
                )
            }
        }
        rule.waitForIdle()
        val bar = rule.onNodeWithTag("row").getBoundsInRoot()
        assertTrue("$bar", bar.left.value in 3.5f..7.5f && bar.right.value in 952.5f..956.5f)
        assertEquals(Color.Red.toArgb(), edge("row", inside = 1.5f))
        assertEquals(Color.Red.toArgb(), pixel("row") { b -> b.width.value - 1.5f to b.height.value / 2 })
    }

    /** A button is 40 dp high in the 48 dp it's touched in: the box round it is what [pixel] measures from. */
    private fun showButton(button: @Composable (Modifier) -> Unit) = showOn(tv = true) {
        Box(Modifier.background(Color.Black).padding(10.dp)) { Box(Modifier.testTag("box")) { button(Modifier.testTag("row")) } }
    }

    private fun down(from: Float): Int = pixel("box") { b -> b.width.value / 2 to b.height.value / 2 - 20 + from }

    @Test
    fun `a Material button has the ring on itself, at full strength`() {
        showButton { m -> Button(onClick = { }, modifier = m, colors = ButtonDefaults.buttonColors(containerColor = Color.Gray)) { Text("Get started") } }
        assertEquals(Color.Red.toArgb(), down(1.5f))
        assertNotEquals(Color.Red.toArgb(), down(-2.5f))
        assertNotEquals(Color.Red.toArgb(), down(7f))
    }

    @Test
    fun `a round button has a round ring`() {
        showButton { m -> IconButton(onClick = { }, modifier = m) { Box(Modifier.size(24.dp)) } }
        assertEquals(Color.Red.toArgb(), down(1.5f))
        assertEquals(Color.Black.toArgb(), pixel("box") { b -> b.width.value / 2 - 18 to b.height.value / 2 - 18 })
    }

    @Test
    fun `a button that brings its own ring has that one alone`() {
        showButton { m -> TextButton(onClick = { }, modifier = m.tvFocusRingAround(corner = 20.dp, above = 0.dp)) { Text("Try again") } }
        assertEquals(Color.Red.toArgb(), pixel("box") { b -> 1.5f - TvRingRoom.value to b.height.value / 2 })
        assertNotEquals(Color.Red.toArgb(), pixel("box") { b -> 1.5f to b.height.value / 2 })
    }

    @Test
    fun `a button that lost the highlight as it was switched off has no ring`() {
        var on by mutableStateOf(true)
        showButton { m -> TextButton(onClick = { }, modifier = m, enabled = on) { Text("Save") } }
        assertEquals(Color.Red.toArgb(), down(1.5f))
        on = false
        assertNotEquals(Color.Red.toArgb(), down(1.5f))
    }

    @Test
    fun `a Material surface's tint doesn't dull its ring`() {
        val shape = RoundedCornerShape(16.dp)
        showButton { m -> Surface(onClick = { }, shape = shape, color = Color.Gray, modifier = m.tvSeenRing(shape)) { Box(Modifier.size(90.dp, 40.dp)) } }
        assertEquals(Color.Red.toArgb(), down(1.5f))
    }

    @Test
    fun `a phone draws none`() {
        show(tv = false)
        assertNotEquals(Color.Red.toArgb(), edge("row"))
    }
}
