package com.stash.core.ui.theme

import android.app.Application
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.stash.core.ui.components.tvFocusRingAround

/** The ring a TV draws on anything clicked, read from its pixels: a plain click has none of its own. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvHighlightTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var primary by mutableStateOf(Color.Red)

    private fun show(tv: Boolean, ring: Modifier = Modifier) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, tv)
        lateinit var input: InputModeManager
        rule.setContent {
            input = LocalInputModeManager.current
            StashTheme(darkTheme = true) {
                MaterialTheme(colorScheme = MaterialTheme.colorScheme.copy(primary = primary)) {
                    TvHighlight {
                        Column(Modifier.padding(10.dp)) {
                            listOf("row", "other").forEach {
                                Box(Modifier.testTag(it).then(ring).size(200.dp, 90.dp).background(Color.Gray).clickable { })
                            }
                        }
                    }
                }
            }
        }
        rule.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
        rule.onNodeWithTag("row").performSemanticsAction(SemanticsActions.RequestFocus)
    }

    /** The colour in the middle of [tag]'s left edge, [inside] it: where the ring runs. */
    private fun edge(tag: String, inside: Float = 1.5f): Int {
        rule.waitForIdle()
        val b = rule.onNodeWithTag(tag).getBoundsInRoot()
        val d = rule.density.density
        var pixel = 0
        rule.runOnUiThread {
            val view = rule.activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bmp))
            pixel = bmp.getPixel(((b.left.value + inside) * d).toInt(), ((b.top.value + b.bottom.value) / 2 * d).toInt())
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
    fun `a phone draws none`() {
        show(tv = false)
        assertNotEquals(Color.Red.toArgb(), edge("row"))
    }
}
