package com.stash.core.data.mix

import com.stash.core.data.blocklist.BlocklistGuard
import com.stash.core.data.db.dao.DiscoveryQueueDao
import com.stash.core.data.db.dao.ListeningEventDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.dao.TrackSkipEventDao
import com.stash.core.data.db.dao.TrackTagDao
import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.db.entity.TrackEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How [MixGenerator] reads the library. A mix weighs every song to pick a few dozen; on a 66,700-song library
 * (measured 2026-12-14) whole rows of all of them cost about 150 MB a read, and three refresh runs that began
 * together at a cold start took the app to 490 MB of its 512 MB. So: five columns of each song while choosing,
 * whole rows only of the picks, and one reader at a time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MixGeneratorPoolTest {

    // Strict: a read of the library this test did not allow (TrackDao.getAllDownloaded, whole rows) throws.
    private val trackDao: TrackDao = mockk()
    private val trackTagDao: TrackTagDao = mockk(relaxed = true)
    private val listeningEventDao: ListeningEventDao = mockk(relaxed = true)

    private fun generator(streamOnly: Boolean = false) = MixGenerator(
        trackDao,
        trackTagDao,
        listeningEventDao,
        mockk<DiscoveryQueueDao>(relaxed = true),
        mockk<BlocklistGuard>(relaxed = true),
        mockk<TrackSkipEventDao>(relaxed = true),
        streamSwitch(streamOnly),
    )

    @Test fun `a mix reads whole rows only of the songs it picked`() = runTest {
        trackDao.stubLibrary((1L..500L).map { track(it) })
        val asked = mutableListOf<List<Long>>()
        coEvery { trackDao.getByIds(capture(asked)) } answers { firstArg<List<Long>>().map { track(it) } }

        val result = generator().generate(recipe(targetLength = 20))

        assertEquals(20, result.size)
        assertEquals("one read of whole rows", 1, asked.size)
        assertEquals("of the picks and nothing else", result.map { it.id }, asked.single())
        coVerify(exactly = 1) { trackDao.getMixPoolDownloaded() }
    }

    @Test fun `the picks come back in the order the mix chose, whatever order the database returns them in`() = runTest {
        // One loved song among fifty: its boost (0.5) is more than the day's shuffle can move a song (0.1).
        trackDao.stubLibrary((1L..50L).map { track(it, loved = it == 37L) })

        val result = generator().generate(recipe(targetLength = 10))

        assertEquals(37L, result.first().id)
        assertEquals(10, result.map { it.id }.toSet().size)
    }

    @Test fun `a song deleted while the mix was choosing is left out`() = runTest {
        trackDao.stubLibrary((1L..5L).map { track(it) })
        coEvery { trackDao.getByIds(any()) } answers { firstArg<List<Long>>().filter { it != 3L }.map { track(it) } }

        val result = generator().generate(recipe(targetLength = 10))

        assertEquals(setOf(1L, 2L, 4L, 5L), result.map { it.id }.toSet())
    }

    @Test fun `Stream only reads its own pool, the same five columns`() = runTest {
        trackDao.stubLibrary((1L..5L).map { track(it) }, streamOnly = true)

        val result = generator(streamOnly = true).generate(recipe(targetLength = 10))

        assertEquals(5, result.size)
        coVerify(exactly = 1) { trackDao.getMixPoolStreamLibrary() }
        coVerify(exactly = 0) { trackDao.getMixPoolDownloaded() }
    }

    @Test fun `made offline in Stream only, the songs on the phone come first`() = runTest {
        trackDao.stubLibrary((1L..60L).map { track(it) }, streamOnly = true)
        val here = listOf(7L, 19L, 23L, 31L, 48L, 52L)
        coEvery { trackDao.getMixPoolDownloaded() } returns here.map { track(it).asPool() }

        val result = generator(streamOnly = true).generate(recipe(targetLength = 10), offline = true)

        assertEquals(10, result.size)
        assertEquals("the rest of the library only fills up", here.toSet(), result.take(6).map { it.id }.toSet())
    }

    @Test fun `two refreshes take turns - the second reads the library only when the first is done`() = runTest {
        val library = (1L..30L).map { track(it) }
        trackDao.stubLibrary(library)
        val firstMayGoOn = CompletableDeferred<Unit>()
        var reads = 0
        coEvery { trackDao.getMixPoolDownloaded() } coAnswers {
            reads++
            if (reads == 1) firstMayGoOn.await()
            library.map { it.asPool() }
        }
        val generator = generator()

        val first = async { generator.generate(recipe(targetLength = 10)) }
        val second = async { generator.generate(recipe(targetLength = 10).copy(id = 2L)) }
        runCurrent()

        assertEquals("the second run waits while the first holds the library", 1, reads)
        firstMayGoOn.complete(Unit)
        assertEquals(10, first.await().size)
        assertEquals(10, second.await().size)
        assertEquals(2, reads)
    }

    @Test fun `the mix builder waits its turn too`() = runTest {
        val library = (1L..30L).map { track(it) }
        trackDao.stubLibrary(library)
        val refreshMayGoOn = CompletableDeferred<Unit>()
        var reads = 0
        coEvery { trackDao.getMixPoolDownloaded() } coAnswers {
            reads++
            if (reads == 1) refreshMayGoOn.await()
            library.map { it.asPool() }
        }
        val generator = generator()

        val refresh = async { generator.generate(recipe(targetLength = 10)) }
        val builder = async { generator.fitsInLibrary(StashMixRecipeEntity(name = "", algo = 2)) }
        runCurrent()

        assertEquals(1, reads)
        refreshMayGoOn.complete(Unit)
        assertEquals(10, refresh.await().size)
        assertEquals(30, builder.await().size)
    }

    @Test fun `a refresh that is cancelled while it waits lets the next one through`() = runTest {
        val library = (1L..30L).map { track(it) }
        trackDao.stubLibrary(library)
        val firstMayGoOn = CompletableDeferred<Unit>()
        var reads = 0
        coEvery { trackDao.getMixPoolDownloaded() } coAnswers {
            reads++
            if (reads == 1) firstMayGoOn.await()
            library.map { it.asPool() }
        }
        val generator = generator()

        val first = async { generator.generate(recipe(targetLength = 10)) }
        val waiting = async { generator.generate(recipe(targetLength = 10).copy(id = 2L)) }
        runCurrent()
        waiting.cancel()
        first.cancel()
        runCurrent()

        // Both gone, one of them while it held the library: the next reader is not left waiting.
        val next = generator.generate(recipe(targetLength = 10).copy(id = 3L))
        assertEquals(10, next.size)
        assertTrue(first.isCancelled && waiting.isCancelled)
    }

    private fun recipe(targetLength: Int) = StashMixRecipeEntity(
        id = 1L,
        name = "Test",
        discoveryRatio = 0f,
        targetLength = targetLength,
        freshnessWindowDays = 0,
    )

    private fun track(id: Long, loved: Boolean = false) = TrackEntity(
        id = id,
        title = "Track $id",
        artist = "Artist $id",
        canonicalTitle = "track $id",
        canonicalArtist = "artist $id",
        isDownloaded = true,
        lastfmUserLoved = loved,
    )
}
