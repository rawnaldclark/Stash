package com.stash.core.data.mix

import com.stash.core.data.blocklist.BlocklistGuard
import com.stash.core.data.db.dao.DiscoveryQueueDao
import com.stash.core.data.db.dao.ListeningEventDao
import com.stash.core.data.db.dao.ListeningEventDao.TrackPlayCountWithLatest
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.dao.TrackSkipEventDao
import com.stash.core.data.db.dao.TrackTagDao
import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.db.entity.TrackTagEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Tests for [MixGenerator.generate]'s v0.9.20 shortfall-fill threshold.
 * The old gate was `discoveryRatio < 1.0f`; the new gate is
 * `discoveryRatio < 0.5f` — high-discovery recipes return a sparser
 * library slice rather than backfilling from the rest of the library.
 */
class MixGeneratorShortfallFillTest {

    private val trackDao: TrackDao = mockk()
    private val trackTagDao: TrackTagDao = mockk(relaxed = true)
    private val listeningEventDao: ListeningEventDao = mockk(relaxed = true)
    private val discoveryQueueDao: DiscoveryQueueDao = mockk(relaxed = true)
    private val blocklistGuard: BlocklistGuard = mockk(relaxed = true)
    private val trackSkipEventDao: TrackSkipEventDao = mockk(relaxed = true)
    private lateinit var generator: MixGenerator

    @Before fun setUp() {
        generator = MixGenerator(
            trackDao,
            trackTagDao,
            listeningEventDao,
            discoveryQueueDao,
            blocklistGuard,
            trackSkipEventDao,
            com.stash.core.data.mix.streamSwitch(),
        )
        coEvery { listeningEventDao.getPlayCountsSinceWithLatest(any()) } returns emptyList()
        coEvery { listeningEventDao.getTrackIdsPlayedSince(any()) } returns emptyList()
        coEvery { trackTagDao.getByTracks(any()) } returns emptyList()
    }

    @Test fun `shortfall fill triggers at discoveryRatio = 0_4`() = runTest {
        trackDao.stubLibrary((1L..50L).map { stubTrack(it) })

        val result = generator.generate(
            stubRecipe(discoveryRatio = 0.4f, targetLength = 50),
        )

        // librarySlots = 50 * (1 - 0.4) = 30; pool = 50; shortfall fills to 50.
        assertEquals(50, result.size)
    }

    @Test fun `shortfall fill does NOT trigger at discoveryRatio = 0_5`() = runTest {
        trackDao.stubLibrary((1L..50L).map { stubTrack(it) })

        val result = generator.generate(
            stubRecipe(discoveryRatio = 0.5f, targetLength = 50),
        )

        // librarySlots = 50 * (1 - 0.5) = 25; no shortfall fill.
        assertEquals(25, result.size)
    }

    @Test fun `shortfall fill does NOT trigger at discoveryRatio = 0_85`() = runTest {
        trackDao.stubLibrary((1L..50L).map { stubTrack(it) })

        val result = generator.generate(
            stubRecipe(discoveryRatio = 0.85f, targetLength = 40),
        )

        // librarySlots = 40 - 34 recommendations = 6 (MixSlots; the old
        // truncation of 40 * (1f - 0.85f) = 5.9999... made it 5). The key
        // assertion is that this is far below targetLength = 40 — i.e. no
        // shortfall fill triggered.
        assertEquals(6, result.size)
    }

    /** A mix from New mix keeps its length: after the library's places come more of theirs, for the ones nothing is found for. */
    @Test fun `a mix that keeps its length gets as many songs as it is long, at any balance`() = runTest {
        trackDao.stubLibrary((1L..50L).map { stubTrack(it) })

        val half = generator.generate(stubRecipe(discoveryRatio = 0.5f, targetLength = 15).copy(algo = 2))
        val mostlyNew = generator.generate(stubRecipe(discoveryRatio = 0.85f, targetLength = 40).copy(algo = 2))

        assertEquals(15, half.size)
        assertEquals("no song twice", 15, half.distinctBy { it.id }.size)
        assertEquals(40, mostlyNew.size)
    }

    @Test fun `their own songs come once, in whatever versions the library has them, and a remix is its own`() = runTest {
        val song = "Music Sounds Better With You"
        fun house(id: Long, title: String) = stubTrack(id).copy(title = title, artist = "Stardust")
        trackDao.stubLibrary((1L..10L).map { stubTrack(it) } + house(11, song) + house(12, "$song - Radio Edit") + house(13, "$song (2018 Remaster)") + house(14, "$song - Bob Sinclar Remix"))

        for (ratio in listOf(0f, 0.4f, 0.85f)) {
            val result = generator.generate(stubRecipe(discoveryRatio = ratio, targetLength = 14).copy(algo = 2))
            assertEquals("ten others, the song and its remix, at $ratio", 12, result.size)
            assertEquals(1, result.count { it.id in 11L..13L })
            assertTrue(result.any { it.id == 14L })
        }
    }

    @Test fun `only new songs stays only new, also in a mix that keeps its length`() = runTest {
        trackDao.stubLibrary((1L..50L).map { stubTrack(it) })
        assertTrue(generator.generate(stubRecipe(discoveryRatio = 1.0f, targetLength = 15).copy(algo = 2)).isEmpty())
    }

    @Test fun `the shipped Daily Discover never reads the downloads`() = runTest {
        trackDao.stubLibrary((1L..50L).map { stubTrack(it) })
        val daily = StashMixDefaults.ALL.single { it.name == "Daily Discover" }.copy(id = 1L)

        val result = generator.generate(daily)

        // All 40 places are recommendations (materializeMix fills them); none are downloads.
        assertTrue("expected empty, got ${result.size}", result.isEmpty())
        coVerify(exactly = 0) { trackDao.getMixPoolDownloaded() }
    }

    @Test fun `pure discovery recipe at ratio = 1_0 returns empty library slice`() = runTest {
        trackDao.stubLibrary((1L..50L).map { stubTrack(it) })

        val result = generator.generate(
            stubRecipe(discoveryRatio = 1.0f, targetLength = 50),
        )

        // librarySlots = 0; no shortfall fill (already gated by < 0.5).
        assertTrue("expected empty, got ${result.size}", result.isEmpty())
        // ...so the library is not even loaded, let alone scored.
        coVerify(exactly = 0) { trackDao.getMixPoolDownloaded() }
    }

    /**
     * Scoring reads track tags in batches. One query per library track (and
     * per played track) was tens of thousands of queries per refresh on a
     * large library, repeated for every recipe.
     */
    @Test fun `tags are read in batched queries and not one per track`() = runTest {
        trackDao.stubLibrary((1L..50L).map { stubTrack(it) })
        coEvery { listeningEventDao.getPlayCountsSinceWithLatest(any()) } returns listOf(
            TrackPlayCountWithLatest(trackId = 1L, plays = 3, latestPlayedAt = System.currentTimeMillis()),
        )
        coEvery { trackTagDao.getByTracks(any()) } answers {
            firstArg<List<Long>>().map { id ->
                TrackTagEntity(trackId = id, tag = "indie", weight = 50f, source = "TRACK", fetchedAt = 0L)
            }
        }

        val result = generator.generate(stubRecipe(discoveryRatio = 0.4f, targetLength = 50))

        assertEquals(50, result.size)
        coVerify(exactly = 0) { trackTagDao.getByTrack(any()) }
        // One for the user's tag vector, one for the candidate pool.
        coVerify(exactly = 2) { trackTagDao.getByTracks(any()) }
    }

    private fun stubRecipe(discoveryRatio: Float, targetLength: Int) = StashMixRecipeEntity(
        id = 1L,
        name = "Test",
        discoveryRatio = discoveryRatio,
        targetLength = targetLength,
        freshnessWindowDays = 0,
    )

    private fun stubTrack(id: Long) = TrackEntity(
        id = id,
        title = "Track $id",
        artist = "Artist $id",
        canonicalTitle = "track $id",
        canonicalArtist = "artist $id",
        isDownloaded = true,
    )
}
