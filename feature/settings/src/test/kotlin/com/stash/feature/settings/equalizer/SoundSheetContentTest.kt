package com.stash.feature.settings.equalizer

import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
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
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.toSize
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.media.equalizer.BitPerfectDac
import com.stash.core.media.equalizer.EqLooks
import com.stash.core.media.equalizer.Look
import com.stash.core.media.equalizer.LoudnessState
import com.stash.core.ui.theme.StashTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt

/** The Sound sheet drawn with the real strings: the bands as sliders, the looks, compare, saving, casting, a DAC. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h2400dp")
class SoundSheetContentTest {
    @get:Rule val rule = createComposeRule()

    private val bands = mutableListOf<Pair<Int, Double>>()
    private val compares = mutableListOf<Boolean>()
    private val saved = mutableListOf<String>()
    private val picked = mutableListOf<String>()
    private val boosts = mutableListOf<Float>()
    private val songs = mutableListOf<Pair<Long, Float>>()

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
        setBoost = { boosts += it },
        setSongVolume = { id, db -> songs += id to db },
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

    @Test fun `the volume boost is a slider from Off, in whole dB, and says what it does`() {
        show(SoundUiState())
        rule.onNodeWithText("Volume boost").assertIsDisplayed()
        rule.onNodeWithText("Off").assertIsDisplayed()
        rule.onNodeWithText("Plays music louder than your phone's highest volume.").assertIsDisplayed()
        val slider = rule.onNodeWithTag("sound_boost")
        slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Volume boost")))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Off"))
        val range = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertThat(range.range.start).isEqualTo(0f)
        assertThat(range.range.endInclusive).isEqualTo(LoudnessState.BOOST_MAX_DB)
        assertThat(range.steps).isEqualTo(9)
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(6f) }
        assertThat(boosts).containsExactly(6f)
    }

    @Test fun `with a boost up the sheet says so, with a word of care, and the switch's line promises nothing`() {
        show(SoundUiState(boostDb = 6f))
        rule.onNodeWithText("+6 dB").assertIsDisplayed()
        rule.onNodeWithText("Loud music can harm your hearing and small speakers", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Equalizer off.").assertIsDisplayed()
        rule.onNodeWithText("You hear the song as it was made", substring = true).assertDoesNotExist()
    }

    /** Real letters (NATIVE), on a phone's width: the word of care is a line longer than the one it takes over from. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [34], qualifiers = "w393dp-h2400dp")
    fun `turning the boost up moves nothing on the sheet`() {
        var state by mutableStateOf(SoundUiState())
        rule.setContent { StashTheme(darkTheme = true) { SoundSheetContent(state = state, actions = actions, onClose = {}) } }
        fun height() = rule.onNodeWithTag("sound_boost_part").fetchSemanticsNode().size.height
        val off = height()
        state = state.copy(boostDb = 6f)
        rule.waitForIdle()
        rule.onNodeWithText("Loud music can harm your hearing and small speakers", substring = true).assertIsDisplayed()
        assertThat(height()).isEqualTo(off)
    }

    @Test fun `where the boost can't reach the sound it can't be set, says why, and keeps its value`() {
        var state by mutableStateOf(SoundUiState(boostDb = 4f, boostOut = BoostOut.Elsewhere("Chrome on Windows")))
        rule.setContent { StashTheme(darkTheme = true) { SoundSheetContent(state = state, actions = actions, onClose = {}) } }
        for ((out, words) in listOf(
            BoostOut.Elsewhere("Chrome on Windows") to "Chrome on Windows plays the music itself, so Stash can't make it louder.",
            BoostOut.TidalApp to "Your Tidal app plays this song, so Stash can't make it louder.",
            BoostOut.BitPerfect("FiiO KA3") to "FiiO KA3 plays bit-perfect, so your songs stay untouched and there's no boost.",
        )) {
            state = state.copy(boostOut = out)
            rule.waitForIdle()
            rule.onNodeWithText(words).assertIsDisplayed()
            rule.onNodeWithTag("sound_boost").assertIsNotEnabled()
            rule.onNodeWithText("+4 dB").assertIsDisplayed()
        }
        state = state.copy(boostOut = null) // back on the phone
        rule.waitForIdle()
        rule.onNodeWithTag("sound_boost").assertIsEnabled()
        rule.onNodeWithText("+4 dB").assertIsDisplayed()
    }

    // --- large text ---

    private var width by mutableStateOf(411)
    private var textSize by mutableStateOf(1f)
    private var shown by mutableStateOf(SoundUiState())

    /** The sheet as [shown], on a phone [width] dp wide with its text [textSize] times the ordinary size. */
    private fun showSized() = rule.setContent {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, textSize)) {
            StashTheme(darkTheme = true) {
                Box(Modifier.width(width.dp)) { SoundSheetContent(state = shown, actions = actions, onClose = {}) }
            }
        }
    }

    private class Words(val text: String, val whole: Boolean, val box: Rect)

    /** Every text on the sheet but the looks' (a row that scrolls sideways, with an end that is cut by design). */
    private fun words(): List<Words> =
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNodes()
            .filterNot { node -> generateSequence(node) { it.parent }.any { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("look_") == true } }
            .mapNotNull { node ->
                val laidOut = mutableListOf<TextLayoutResult>()
                node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(laidOut)
                val text = laidOut.firstOrNull() ?: return@mapNotNull null
                val said = text.layoutInput.text.text
                val brokenWord = (0 until text.lineCount - 1).map { text.getLineEnd(it) }
                    .any { it in 1 until said.length && !said[it - 1].isWhitespace() && !said[it].isWhitespace() && said[it - 1] != '-' }
                val whole = !text.didOverflowHeight && !brokenWord && !text.isLineEllipsized(text.lineCount - 1)
                if (said.isEmpty()) null else Words(said, whole, Rect(node.positionInRoot, node.size.toSize()))
            }

    /** Every word whole, none over another, none past the phone's edge (to a pixel). */
    private fun assertReadable(where: String) {
        val all = words()
        assertWithMessage("$where: cut off or broken").that(all.filterNot { it.whole }.map { it.text }).isEmpty()
        val edge = rule.density.run { width.dp.toPx() }
        assertWithMessage("$where: past the edge").that(all.filter { it.box.left < -1f || it.box.right > edge + 1f }.map { it.text }).isEmpty()
        val over = all.flatMapIndexed { i, a ->
            all.drop(i + 1).filter { b ->
                val both = a.box.intersect(b.box)
                both.width > 1f && both.height > 1f
            }.map { "${a.text} and ${it.text}" }
        }
        assertWithMessage("$where: one over the other").that(over).isEmpty()
    }

    /** Real letters (NATIVE). The bands stand where their numbers are longest, side by side. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [34], qualifiers = "w411dp-h2400dp-xhdpi")
    fun `with large text every word on the sheet is whole, and none lies over another`() {
        val dac = BitPerfectDac("usb:FiiO KA3", "FiiO KA3")
        val car = Look("u_1", "Car", EqLooks.builtIn("warm")!!.bands)
        val long = Look("u_2", "Late night on the couch", EqLooks.builtIn("warm")!!.bands) // 23 letters: 24 is the most
        val states = mapOf(
            "on" to SoundUiState(on = true, bands = List(10) { if (it % 2 == 0) -11.5 else -10.5 }, bass = -5.5, treble = -5.5, look = null),
            "off" to SoundUiState(),
            "comparing" to bass.copy(comparing = true),
            "a saved look" to bass.copy(bands = car.bands, look = car.id, savedLooks = listOf(car)),
            "a saved look with a long name" to bass.copy(bands = long.bands, look = long.id, savedLooks = listOf(car, long)),
            "a DAC, bit-perfect" to SoundUiState(dac = dac),
            "a DAC, not bit-perfect" to bass.copy(dac = dac),
            "casting" to bass.copy(castingTo = "Living room TV"),
            "a boost up" to SoundUiState(boostDb = 10f),
            "a browser plays" to SoundUiState(boostDb = 10f, boostOut = BoostOut.Elsewhere("Chrome on Windows")),
            "a song turned down" to SoundUiState(boostDb = 10f, song = lanterns.copy(db = -10f)),
            "a song while a browser plays" to SoundUiState(song = lanterns.copy(db = 10f), boostOut = BoostOut.Elsewhere("Chrome on Windows")),
        )
        showSized()
        for (w in listOf(320, 360, 411)) for (size in listOf(1.15f, 1.3f, 1.5f, 1.8f, 2f)) for ((name, state) in states) {
            width = w
            textSize = size
            shown = state
            rule.waitForIdle()
            assertReadable("$name, $w dp, text at ${(size * 100).roundToInt()} %")
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [34], qualifiers = "w411dp-h2400dp-xhdpi")
    fun `at the ordinary text size the sheet is the mockup's`() {
        showSized()
        for (w in listOf(360, 411)) {
            width = w
            rule.waitForIdle()
            fun box(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot()
            fun near(what: String, found: Dp, wanted: Dp) = assertWithMessage("$what, $w dp").that(found.value).isWithin(1f).of(wanted.value)
            val card = box("sound_curve")
            near("the card's height", card.height, 294.dp)
            // 31 Hz: 6.46 % along the plot, from 26 dp in to 6 dp before the card's end; its slider 16 dp to each side.
            near("the first band", box("sound_band_0").left, 16.dp + 26.dp + (w - 64).dp * 0.0646f - 16.dp)
            near("the plot's top", box("sound_band_0").top - card.top, 28.dp)
            // Between its name's 52 dp and its value's 56 (by its middle: a slider's node reaches past it at both ends).
            val slider = box("sound_tone_Bass")
            near("Bass's slider", (slider.left + slider.right) / 2, ((16 + 52 + 12) + (w - 16 - 56 - 12)).dp / 2)
            near("Bass's row", box("sound_tone_Treble").top - box("sound_tone_Bass").top, 44.dp)
            near("the compare button", box("sound_compare").right, (w - 16).dp)
            near("the compare button's height", box("sound_compare").height, 44.dp)
            near("what is said beside it", box("sound_truth").left, 16.dp)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [34], qualifiers = "w411dp-h2400dp-xhdpi")
    fun `the button held to compare stays under the finger, whatever the text size`() {
        showSized()
        for (size in listOf(1f, 1.5f, 2f)) {
            textSize = size
            shown = bass
            rule.waitForIdle()
            val before = rule.onNodeWithTag("sound_compare").getUnclippedBoundsInRoot()
            shown = bass.copy(comparing = true)
            rule.waitForIdle()
            assertThat(rule.onNodeWithTag("sound_compare").getUnclippedBoundsInRoot()).isEqualTo(before)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [34], qualifiers = "w411dp-h2400dp-xhdpi")
    fun `the bubble over the finger is whole at both ends of the graph, at the largest text too`() {
        textSize = 2f
        width = 360
        shown = SoundUiState(on = true, bands = List(10) { if (it == 0) 11.5 else -11.5 }, look = null)
        showSized()
        for ((band, name) in listOf(0 to "31 Hz", 9 to "16 kHz")) {
            rule.onNodeWithTag("sound_band_$band").performTouchInput { down(center) }
            rule.waitForIdle()
            val card = rule.onNodeWithTag("sound_curve", useUnmergedTree = true).getUnclippedBoundsInRoot()
            val said = rule.onNodeWithText(name, useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertThat(said.left).isAtLeast(card.left)
            assertThat(said.right).isAtMost(card.right)
            assertThat(said.top).isAtLeast(card.top)
            assertThat(said.bottom).isAtMost(card.bottom)
            rule.onNodeWithTag("sound_band_$band").performTouchInput { up() }
            rule.waitForIdle()
        }
    }

    private val lanterns = SoundSong(7, "Paper Lanterns")

    @Test fun `this song has a slider of its own, louder and quieter in whole dB, and TalkBack hears whose it is`() {
        show(SoundUiState(song = lanterns.copy(db = -3f)))
        rule.onNodeWithText("This song").assertIsDisplayed()
        rule.onNodeWithText("−3 dB").assertIsDisplayed()
        rule.onNodeWithText("Louder or quieter each time you play Paper Lanterns").assertIsDisplayed()
        val slider = rule.onNodeWithTag("sound_song")
        slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Volume of this song, Paper Lanterns")))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "−3 dB"))
        val range = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertThat(range.range.start).isEqualTo(-10f)
        assertThat(range.range.endInclusive).isEqualTo(10f)
        assertThat(range.steps).isEqualTo(19)
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(5f) }
        assertThat(songs).containsExactly(7L to 5f)
        assertThat(boosts).isEmpty()
        // The equalizer is off, but the song isn't heard as it was made.
        rule.onNodeWithText("Equalizer off.").assertIsDisplayed()
    }

    @Test fun `with nothing playing there is no slider for a song`() {
        show(SoundUiState())
        rule.onNodeWithTag("sound_song_part").assertDoesNotExist()
        rule.onNodeWithText("Equalizer off. You hear the song as it was made.").assertIsDisplayed()
    }

    @Test fun `out of reach, the song's volume can't be set either, and the boost's words above it say why`() {
        show(SoundUiState(song = lanterns.copy(db = 4f), boostOut = BoostOut.BitPerfect("FiiO KA3")))
        rule.onNodeWithTag("sound_song").assertIsNotEnabled()
        rule.onNodeWithText("+4 dB").assertIsDisplayed()
        rule.onNodeWithText("FiiO KA3 plays bit-perfect, so your songs stay untouched and there's no boost.").assertIsDisplayed()
    }

    /** Real letters (NATIVE) at Android's largest font size, on a narrow phone. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [34], qualifiers = "w360dp-h2400dp")
    fun `at the largest text size every word of it can be read`() {
        rule.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density, fontScale = 2f),
            ) {
                StashTheme(darkTheme = true) { SoundSheetContent(state = SoundUiState(song = lanterns.copy(db = 10f)), actions = actions, onClose = {}) }
            }
        }
        for (words in listOf("This song", "+10 dB", "Louder or quieter each time you play Paper Lanterns")) {
            val laidOut = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            rule.onNodeWithText(words).assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(laidOut) }
            // By its lines: hasVisualOverflow compares with the room a text could have had, so it is true of any short one.
            val text = laidOut.single()
            val last = text.lineCount - 1
            assertWithMessage("$words: cut short").that(text.isLineEllipsized(last)).isFalse()
            assertWithMessage("$words: its last letter").that(text.getLineEnd(last, visibleEnd = true)).isEqualTo(words.length)
            assertWithMessage("$words: its widest line").that((0..last).maxOf { text.getLineRight(it) }).isAtMost(text.size.width + 1f)
            assertWithMessage("$words: its last line").that(text.getLineBottom(last)).isAtMost(text.size.height + 1f)
        }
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
