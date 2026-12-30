package com.stash.feature.library

import android.content.res.Resources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * An empty Library tab names the search or filter that emptied it; it used to say "Sync your
 * library to see tracks here" under a forgotten FLAC filter or a search that matched nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibraryEmptyCopyTest {

    private val resources: Resources by lazy { RuntimeEnvironment.getApplication().resources }

    @Test fun `no search and no filter keeps the tab's own empty line`() {
        assertNull(noMatchMessage(EmptyTab.SONGS, query = "  ", resources = resources, filter = SourceFilter.ALL))
    }

    @Test fun `a filter alone is named`() {
        assertEquals("No FLAC songs in your library", noMatchMessage(EmptyTab.SONGS, "", resources, SourceFilter.FLAC))
        assertEquals(
            "No 44.1 kHz FLAC songs in your library",
            noMatchMessage(EmptyTab.SONGS, "", resources, SourceFilter.FLAC, flacRate = 44_100),
        )
    }

    @Test fun `a search alone is quoted`() {
        assertEquals("No artists match “beatles”", noMatchMessage(EmptyTab.ARTISTS, " beatles ", resources))
    }

    @Test fun `search and filter together`() {
        assertEquals(
            "No Non-FLAC songs match “beatles”",
            noMatchMessage(EmptyTab.SONGS, "beatles", resources, SourceFilter.NON_FLAC),
        )
    }

    @Test fun `only a real filter has a label`() {
        assertNull(sourceFilterLabel(SourceFilter.ALL, resources))
        assertEquals("YouTube", sourceFilterLabel(SourceFilter.YOUTUBE, resources))
    }

    // ── The not-downloaded filter (was "Online" until the mode took that name) ──

    @Test fun `the not-downloaded filter is never called Online, which is the mode's name`() {
        assertEquals("Not downloaded", sourceFilterLabel(SourceFilter.ONLINE, resources))
        for (filter in SourceFilter.entries) {
            assertNotEquals("Online", sourceFilterLabel(filter, resources))
            assertNotEquals("Offline", sourceFilterLabel(filter, resources))
        }
    }

    @Test fun `its chip and empty lines read as plain phrases`() {
        assertEquals("Showing songs that aren't downloaded", activeFilterChipLabel(SourceFilter.ONLINE, resources))
        assertEquals("No songs in your library that aren't downloaded", noMatchMessage(EmptyTab.SONGS, "", resources, SourceFilter.ONLINE))
        assertEquals(
            "No songs that aren't downloaded match “beatles”",
            noMatchMessage(EmptyTab.SONGS, " beatles ", resources, SourceFilter.ONLINE),
        )
    }

    @Test fun `every other filter's chip names it`() {
        assertNull(activeFilterChipLabel(SourceFilter.ALL, resources))
        assertEquals("Showing FLAC only", activeFilterChipLabel(SourceFilter.FLAC, resources))
        assertEquals("Showing 96 kHz FLAC only", activeFilterChipLabel(SourceFilter.FLAC, resources, flacRate = 96_000))
        assertEquals(
            "Showing FLAC with no known sample rate",
            activeFilterChipLabel(SourceFilter.FLAC, resources, flacRate = UNKNOWN_FLAC_RATE),
        )
        assertEquals("Showing Downloaded only", activeFilterChipLabel(SourceFilter.DOWNLOADED, resources))
    }

    // ── A library with nothing downloaded ─────────────────────────────

    @Test fun `with a service connected the empty library leads with Sync`() {
        val prompt = emptyLibraryPrompt(anyServiceConnected = true)
        assertEquals(false, prompt.connectFirst)
        assertEquals(R.string.library_empty_sync, prompt.primaryLabel)
    }

    @Test fun `with nothing connected it leads with connecting a service`() {
        val prompt = emptyLibraryPrompt(anyServiceConnected = false)
        assertEquals(true, prompt.connectFirst)
        assertEquals(R.string.library_empty_connect, prompt.primaryLabel)
    }

    @Test fun `either way it names Search and importing from the phone`() {
        // The words are resources now: read them from the module's strings.xml (tests run in the module's folder).
        val xml = java.io.File("src/main/res/values/strings.xml").readText()
        val names = mapOf(
            R.string.library_empty_body_connected to "library_empty_body_connected",
            R.string.library_empty_body_not_connected to "library_empty_body_not_connected",
        )
        for (connected in listOf(true, false)) {
            val name = names.getValue(emptyLibraryPrompt(connected).body)
            val body = Regex("<string name=\"$name\">(.*?)</string>").find(xml)!!.groupValues[1]
            assertEquals(true, "Search" in body)
            assertEquals(true, "import audio files from this phone" in body)
        }
    }
}
