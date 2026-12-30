package com.stash.feature.nowplaying

import com.stash.core.data.prefs.LyricsPreference
import com.stash.data.lyrics.parser.LrcLine
import com.stash.data.lyrics.translate.LyricsTranslation
import com.stash.data.lyrics.translate.LyricsTranslator
import com.stash.feature.nowplaying.ui.LyricsViewState
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** What the lyrics page tells the translator: its lines, and which of them is being sung. */
@OptIn(ExperimentalCoroutinesApi::class)
class LyricsTranslationViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val sung = slot<() -> Int>()
    private val translator: LyricsTranslator = mockk {
        every { available } returns flowOf(true)
        every { translate(any(), any(), any(), capture(sung)) } returns flowOf(LyricsTranslation.UnknownLanguage)
    }
    private val preference: LyricsPreference = mockk {
        every { translateLyrics } returns flowOf(true)
        every { translateInto } returns flowOf("en")
    }

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun `the translator can ask which line is being sung, as the song goes on`() = runTest(dispatcher) {
        val viewModel = LyricsTranslationViewModel(translator, preference)
        backgroundScope.launch { viewModel.translation.collect {} }
        verify(exactly = 0) { translator.translate(any(), any(), any(), any()) }

        var position = 5_000L
        viewModel.show(LyricsViewState.Synced(listOf(LrcLine(1_000, "uno"), LrcLine(4_000, "dos"), LrcLine(8_000, "tres")), "")) { position }
        verify(exactly = 1) { translator.translate(listOf("uno", "dos", "tres"), "en", true, any()) }
        assertEquals(1, sung.captured())
        position = 9_000L
        assertEquals(2, sung.captured())

        viewModel.show(null) { position }
        assertEquals(LyricsTranslation.None, viewModel.translation.value)
        assertEquals(0, sung.captured())
    }
}
