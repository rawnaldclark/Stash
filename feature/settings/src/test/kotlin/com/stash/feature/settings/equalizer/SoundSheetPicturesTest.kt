package com.stash.feature.settings.equalizer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.stash.core.media.equalizer.EqLooks
import com.stash.core.ui.theme.StashTheme
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Draws the Sound sheet with the volume boost to look at (the pictures land beside the test results). Not kept. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h851dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SoundSheetPicturesTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val nothing = SoundActions(
        setOn = {}, setBand = { _, _ -> }, setBass = {}, setTreble = {}, pickLook = {}, reset = {}, saveLook = { true },
        renameLook = { _, _ -> }, deleteLook = {}, setComparing = {}, setBoost = {},
    )

    private fun picture(name: String, state: SoundUiState, dark: Boolean = true) {
        rule.setContent {
            StashTheme(darkTheme = dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(top = 16.dp)) {
                    SoundSheetContent(state = state, actions = nothing, onClose = {})
                }
            }
        }
        rule.waitForIdle()
        lateinit var bmp: Bitmap
        rule.runOnUiThread {
            val view = rule.activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bmp))
        }
        val dir = File("build/test-results/testDebugUnitTest").also { it.mkdirs() }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private val bass = SoundUiState(on = true, bands = EqLooks.builtIn("bass")!!.bands, look = "bass")

    @Test fun off() = picture("boost-off", bass)
    @Test fun up() = picture("boost-up", bass.copy(boostDb = 6f))
    @Test fun upLight() = picture("boost-up-light", bass.copy(boostDb = 6f), dark = false)
    @Test fun equalizerOff() = picture("boost-equalizer-off", SoundUiState(boostDb = 10f))
    @Test fun casting() = picture("boost-casting", bass.copy(castingTo = "Living room TV", boostDb = 6f, boostOut = BoostOut.Elsewhere("Living room TV")))
}
