package com.stash.core.data.navigation

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.navigation.MusicPage.Kind.ALBUM
import com.stash.core.data.navigation.MusicPage.Kind.ARTIST
import com.stash.core.data.navigation.MusicPageLookups.Companion.SAY_LOOKING_AFTER_MS
import com.stash.core.model.MusicPageQuery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException

/**
 * View Artist and View Album taps while a lookup runs ([MusicPageLookups]): a repeat is ignored, another song's or
 * another entry's replaces it, and a slow one says what it is looking up. The lookups run on the test's own scheduler,
 * in its background scope: nothing here waits on a clock or a thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MusicPageLookupsTest {

    private val sometimes = MusicPageQuery(title = "Sometimes", artist = "My Bloody Valentine", album = "Loveless", videoId = "v1")
    private val soon = MusicPageQuery(title = "Soon", artist = "My Bloody Valentine", album = "Loveless", videoId = "v2")
    private val mbv = MusicPage.LibraryArtist("My Bloody Valentine")
    private val loveless = MusicPage.LibraryAlbum("Loveless", "My Bloody Valentine")

    private val asked = mutableListOf<Pair<MusicPage.Kind, MusicPageQuery>>()
    private val cancelled = mutableListOf<Pair<MusicPage.Kind, MusicPageQuery>>()
    private val answers = mutableListOf<MusicPageLookups.Answer<String>>()

    /** The answer each lookup waits for: the test gives it with [answer]. */
    private val gates = mutableMapOf<Pair<MusicPage.Kind, MusicPageQuery>, CompletableDeferred<MusicPage>>()

    private suspend fun waitForAnswer(kind: MusicPage.Kind, song: MusicPageQuery): MusicPage {
        val key = kind to song
        asked += key
        return try {
            gates.getOrPut(key) { CompletableDeferred() }.await()
        } catch (e: CancellationException) {
            cancelled += key
            throw e
        }
    }

    private fun answer(kind: MusicPage.Kind, song: MusicPageQuery, page: MusicPage) {
        gates.getOrPut(kind to song) { CompletableDeferred() }.complete(page)
    }

    private fun TestScope.lookups(
        find: suspend (MusicPage.Kind, MusicPageQuery) -> MusicPage = { kind, song -> waitForAnswer(kind, song) },
    ): MusicPageLookups<String> {
        val lookups = MusicPageLookups<String>(backgroundScope, find)
        backgroundScope.launch { lookups.found.collect { answers += it } }
        return lookups
    }

    @Test fun `an answer comes back with what was kept with its tap`() = runTest {
        val lookups = lookups()

        lookups.ask(ARTIST, sometimes, "on Home")
        runCurrent()
        answer(ARTIST, sometimes, mbv)
        runCurrent()

        assertThat(answers).containsExactly(MusicPageLookups.Answer(mbv, "on Home"))
    }

    @Test fun `a second tap on the same entry of the same song while it runs is ignored`() = runTest {
        val lookups = lookups()

        lookups.ask(ALBUM, sometimes, "first")
        runCurrent()
        lookups.ask(ALBUM, sometimes, "second")
        runCurrent()
        answer(ALBUM, sometimes, loveless)
        runCurrent()

        assertThat(asked).containsExactly(ALBUM to sometimes)
        assertThat(answers).containsExactly(MusicPageLookups.Answer(loveless, "first"))
    }

    @Test fun `a tap on another song's entry replaces the running lookup`() = runTest {
        val lookups = lookups()

        lookups.ask(ALBUM, sometimes, "first")
        runCurrent()
        lookups.ask(ALBUM, soon, "second")
        runCurrent()
        answer(ALBUM, sometimes, loveless) // too late: that lookup is gone
        answer(ALBUM, soon, loveless)
        runCurrent()

        assertThat(cancelled).containsExactly(ALBUM to sometimes)
        assertThat(answers).containsExactly(MusicPageLookups.Answer(loveless, "second"))
    }

    @Test fun `the same song's other entry replaces it too`() = runTest {
        val lookups = lookups()

        lookups.ask(ARTIST, sometimes, "artist")
        runCurrent()
        lookups.ask(ALBUM, sometimes, "album")
        runCurrent()
        answer(ALBUM, sometimes, loveless)
        runCurrent()

        assertThat(asked).containsExactly(ARTIST to sometimes, ALBUM to sometimes).inOrder()
        assertThat(cancelled).containsExactly(ARTIST to sometimes)
        assertThat(answers).containsExactly(MusicPageLookups.Answer(loveless, "album"))
    }

    @Test fun `once a lookup has answered, the same entry looks up again`() = runTest {
        val lookups = lookups()

        lookups.ask(ARTIST, sometimes, "first")
        runCurrent()
        answer(ARTIST, sometimes, mbv)
        runCurrent()
        lookups.ask(ARTIST, sometimes, "again")
        runCurrent()

        assertThat(asked).hasSize(2)
        assertThat(answers.map { it.asked }).containsExactly("first", "again").inOrder()
    }

    @Test fun `a quick answer shows nothing in between`() = runTest {
        val lookups = lookups()

        lookups.ask(ARTIST, sometimes, "t")
        advanceTimeBy(SAY_LOOKING_AFTER_MS - 1)
        runCurrent()
        assertThat(lookups.looking.value).isNull()
        answer(ARTIST, sometimes, mbv)
        runCurrent()
        advanceTimeBy(SAY_LOOKING_AFTER_MS)
        runCurrent()

        assertThat(lookups.looking.value).isNull()
        assertThat(answers).hasSize(1)
    }

    @Test fun `a slow lookup says what it is looking up until it answers`() = runTest {
        val lookups = lookups()

        lookups.ask(ALBUM, sometimes, "t")
        advanceTimeBy(SAY_LOOKING_AFTER_MS)
        runCurrent()
        assertThat(lookups.looking.value).isEqualTo(ALBUM)
        answer(ALBUM, sometimes, MusicPage.NotFound(ALBUM))
        runCurrent()

        assertThat(lookups.looking.value).isNull()
        assertThat(answers.single().page).isEqualTo(MusicPage.NotFound(ALBUM))
    }

    @Test fun `a replaced lookup's sign goes at once, and the new one says its own when it is slow`() = runTest {
        val lookups = lookups()

        lookups.ask(ALBUM, sometimes, "first")
        advanceTimeBy(SAY_LOOKING_AFTER_MS)
        runCurrent()
        assertThat(lookups.looking.value).isEqualTo(ALBUM)

        lookups.ask(ARTIST, soon, "second")
        assertThat(lookups.looking.value).isNull()
        runCurrent()
        assertThat(lookups.looking.value).isNull()
        advanceTimeBy(SAY_LOOKING_AFTER_MS)
        runCurrent()

        assertThat(lookups.looking.value).isEqualTo(ARTIST)
    }

    @Test fun `a lookup that breaks is told as nothing found, and the next tap works`() = runTest {
        var broken = true
        val lookups = lookups { kind, _ -> if (broken) throw IOException("broken answer") else if (kind == ARTIST) mbv else loveless }

        lookups.ask(ARTIST, sometimes, "first")
        runCurrent()
        broken = false
        lookups.ask(ARTIST, sometimes, "second")
        runCurrent()

        assertThat(answers.map { it.page }).containsExactly(MusicPage.NotFound(ARTIST), mbv).inOrder()
        assertThat(lookups.looking.value).isNull()
    }
}
