package com.stash.feature.settings.equalizer

import android.content.pm.PackageManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.down
import androidx.compose.ui.test.up
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.media.equalizer.BitPerfectDac
import com.stash.core.media.equalizer.EqLooks
import com.stash.core.media.equalizer.Look
import com.stash.core.ui.theme.StashTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The Sound sheet drawn with the real strings: the bands as sliders, the looks, compare, saving, casting, a DAC. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h2400dp")
class SoundSheetContentTest {
    @get:Rule val rule = createComposeRule()

    private val bands = mutableListOf<Pair<Int, Double>>()
    private val compares = mutableListOf<Boolean>()
    private val saved = mutableListOf<String>()
    private val picked = mutableListOf<String>()

    private val actions = SoundActions(
        setOn = {},
        setBand = { i, db -> bands += i to db },
        setBass = {},
        setTreble = {},
        pickLook = { picked += it },
        reset = {},
        saveLook = { saved += it; true },
        renameLook = { _, _ -> },
        deleteLook = {},
        setComparing = { compares += it },
    )

    private fun show(state: SoundUiState) = rule.setContent {
        StashTheme(darkTheme = true) { SoundSheetContent(state = state, actions = actions, onClose = {}) }
    }

    private val bass = SoundUiState(on = true, bands = EqLooks.builtIn("bass")!!.bands, look = "bass")

    @Test fun `each band is a slider TalkBack can read and set - its name, its value, half a dB a step`() {
        show(bass)
        rule.onNodeWithTag("sound_band_2")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("125 Hz")))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "+${fmt(bass.bands[2])} dB"))
        rule.onNodeWithTag("sound_band_5")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("1 kHz")))
        val range = rule.onNodeWithTag("sound_band_2").fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertThat(range.range.start).isEqualTo(-12f)
        assertThat(range.range.endInclusive).isEqualTo(12f)
        assertThat(range.steps).isEqualTo(47)
        rule.onNodeWithTag("sound_band_2").performSemanticsAction(SemanticsActions.SetProgress) { it(3.5f) }
        assertThat(bands).containsExactly(2 to 3.5)
    }

    @Test fun `on a TV the bubble stands beside the band, clear of its ring, and on the card`() {
        shadowOf(RuntimeEnvironment.getApplication().packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, true)
        show(bass)
        val card = rule.onNodeWithTag("sound_curve").getBoundsInRoot()
        for (i in listOf(0, 4, 7, 9)) {
            rule.onNodeWithTag("sound_band_$i").performSemanticsAction(SemanticsActions.RequestFocus)
            rule.waitForIdle()
            val band = rule.onNodeWithTag("sound_band_$i").getUnclippedBoundsInRoot()
            val bubble = rule.onNodeWithTag("sound_bubble", useUnmergedTree = true).getUnclippedBoundsInRoot()
            // The ring reaches 1 dp past the band.
            assertWithMessage("$i: $bubble by $band").that(bubble.left > band.right + 1.dp || bubble.right < band.left - 1.dp).isTrue()
            assertWithMessage("$i: $bubble on $card").that(bubble.left >= card.left && bubble.right <= card.right).isTrue()
        }
    }

    @Test fun `the looks are chips, the chosen one selected, a tap picks one`() {
        show(bass.copy(savedLooks = listOf(Look("u_1", "Car", EqLooks.builtIn("warm")!!.bands))))
        rule.onNodeWithTag("look_bass").assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
        rule.onNodeWithTag("look_flat").assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, false))
        rule.onNodeWithTag("look_u_1").assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, false))
        rule.onNodeWithText("Car").assertIsDisplayed()
        rule.onNodeWithTag("look_warm").performClick()
        assertThat(picked).containsExactly("warm")
    }

    @Test fun `hold to compare - held while the finger is down, let go when it lifts`() {
        show(bass)
        // Nothing is made quieter for the boosts (the spec of 12-17): no line says so.
        rule.onNodeWithText("quieter", substring = true).assertDoesNotExist()
        rule.onNodeWithTag("sound_compare").performTouchInput { down(center) }
        rule.waitForIdle()
        assertThat(compares).containsExactly(true)
        rule.onNodeWithTag("sound_compare").performTouchInput { up() }
        rule.waitForIdle()
        assertThat(compares).containsExactly(true, false).inOrder()
    }

    @Test fun `while comparing the sheet says so and the curve shows the pill`() {
        show(bass.copy(comparing = true))
        rule.onNodeWithText("Without the equalizer, at the same loudness").assertIsDisplayed()
        rule.onNodeWithText("EQ off · same loudness").assertIsDisplayed()
    }

    // The name dialog itself is checked on the phone: Robolectric's Compose never goes idle with a text field in a
    // dialog window. What it saves (trimmed, never blank, at most 24) is SoundViewModelTest's.

    @Test fun `Save as look is a button while the bands are no saved look`() {
        show(bass.copy(look = null))
        rule.onNodeWithText("Save as look").assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button))
    }

    @Test fun `a saved look chosen - the button says it is saved`() {
        val car = Look("u_1", "Car", EqLooks.builtIn("warm")!!.bands)
        show(bass.copy(bands = car.bands, look = car.id, savedLooks = listOf(car)))
        rule.onNodeWithText("Saved as Car").assertIsDisplayed()
    }

    @Test fun `casting - the card says why, the looks and compare go, the bands can't be set`() {
        show(bass.copy(castingTo = "Living room TV"))
        rule.onNodeWithText("Casting to Living room TV").assertIsDisplayed()
        rule.onNodeWithText("Warm").assertDoesNotExist()
        rule.onNodeWithTag("sound_compare").assertDoesNotExist()
        rule.onNodeWithTag("sound_band_0").assertIsNotEnabled()
    }

    @Test fun `on a DAC kept bit-perfect - the line and the truth say so`() {
        val dac = BitPerfectDac("usb:FiiO KA3", "FiiO KA3")
        show(bass.copy(on = false, dac = dac))
        rule.onNodeWithText("FiiO KA3 (USB DAC)").assertIsDisplayed()
        rule.onNodeWithText("Bit-perfect").assertIsDisplayed()
        rule.onNodeWithText("Equalizer off. Bit-perfect to FiiO KA3.").assertIsDisplayed()
    }

    @Test fun `the DAC question - Use equalizer and Keep bit-perfect answer it`() {
        var answer: Boolean? = null
        var shown by mutableStateOf(true)
        val dac = BitPerfectDac("usb:FiiO KA3", "FiiO KA3")
        rule.setContent {
            StashTheme(darkTheme = true) {
                if (shown) DacQuestionDialog(dac, onUse = { answer = true; shown = false }, onKeep = { answer = false; shown = false })
            }
        }
        rule.onNodeWithText("Use the equalizer on this DAC?").assertIsDisplayed()
        rule.onNodeWithText("FiiO KA3 can play your songs bit-perfect", substring = true).assertIsDisplayed()
        rule.onNodeWithTag("dac_keep").performClick()
        assertThat(answer).isFalse()
    }

    @Test fun `values read as the sheet writes them - a sign, one decimal only where needed`() {
        assertThat(formatDb(0.0)).isEqualTo("0")
        assertThat(formatDb(-0.0)).isEqualTo("0")
        assertThat(formatDb(2.0)).isEqualTo("+2")
        assertThat(formatDb(2.5)).isEqualTo("+2.5")
        assertThat(formatDb(-0.5)).isEqualTo("−0.5")
        assertThat(formatDb(-12.0)).isEqualTo("−12")
        assertThat(formatDb(0.04)).isEqualTo("0")
    }

    private fun fmt(db: Double) = formatDb(db).removePrefix("+")
}
