package com.stash.core.data.mix

import com.stash.core.data.blocklist.BlocklistGuard
import com.stash.core.data.db.dao.DiscoveryQueueDao
import com.stash.core.data.db.dao.ListeningEventDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.dao.TrackSkipEventDao
import com.stash.core.data.db.dao.TrackTagDao
import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.db.entity.TrackTagEntity
import com.stash.core.data.mix.v2.MixPicks
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.time.Instant

/** A v2 recipe's library songs: each has to be what the mix asked for by its own tags, and nothing is relaxed. */
class MixGeneratorFitTest {

    private val trackDao: TrackDao = mockk()
    private val trackTagDao: TrackTagDao = mockk(relaxed = true)
    private val listeningEventDao: ListeningEventDao = mockk(relaxed = true)
    private lateinit var generator: MixGenerator

    @Before fun setUp() {
        generator = MixGenerator(
            trackDao,
            trackTagDao,
            listeningEventDao,
            mockk<DiscoveryQueueDao>(relaxed = true),
            mockk<BlocklistGuard>(relaxed = true),
            mockk<TrackSkipEventDao>(relaxed = true),
            com.stash.core.data.mix.streamSwitch(),
        )
        coEvery { listeningEventDao.getPlayCountsSinceWithLatest(any()) } returns emptyList()
        coEvery { listeningEventDao.getTrackIdsPlayedSince(any()) } returns emptyList()
        trackDao.stubLibrary((1L..6L).map { track(it) })
        coEvery { trackTagDao.getByTracks(any()) } returns
            // 1: both, by its own tags. 2: shoegaze only. 3: dream pop only.
            own(1, "shoegaze" to 1f, "dream pop" to 0.7f, "indie" to 0.4f) +
            own(2, "shoegaze" to 1f, "noise pop" to 0.6f, "indie" to 0.4f) +
            own(3, "dream pop" to 1f, "ethereal" to 0.6f, "indie" to 0.4f) +
            // 4: nobody tagged the song; its artist is both. 5: its own tags say otherwise, whatever its artist is.
            artist(4, "shoegaze" to 1f, "dream pop" to 0.8f) +
            own(5, "ambient" to 1f, "drone" to 0.6f, "instrumental" to 0.4f) + artist(5, "shoegaze" to 1f, "dream pop" to 0.8f) +
            // 6: shoegaze, and sad.
            own(6, "shoegaze" to 1f, "sad" to 0.5f, "indie" to 0.4f)
    }

    @Test fun `a mix of two genres keeps the library songs that are both`() = runTest {
        val result = generator.generate(recipe(genres = "shoegaze,dream pop"))

        assertEquals(setOf(1L, 4L), result.map { it.id }.toSet())
    }

    @Test fun `a blend keeps the library songs that are either`() = runTest {
        val result = generator.generate(recipe(genres = "shoegaze,dream pop", blend = true))

        assertEquals(setOf(1L, 2L, 3L, 4L, 6L), result.map { it.id }.toSet())
    }

    @Test fun `a mood ranks the genre's library songs and keeps none out`() = runTest {
        val result = generator.generate(recipe(genres = "shoegaze", moods = "melancholy"))

        assertEquals(setOf(1L, 2L, 4L, 6L), result.map { it.id }.toSet())
        assertEquals(6L, result.first().id)
    }

    @Test fun `a mix the library has nothing for gets no library songs`() = runTest {
        val result = generator.generate(recipe(genres = "cumbia"))

        assertEquals(emptyList<Long>(), result.map { it.id })
    }

    @Test fun `years are not relaxed when nothing is dated`() = runTest {
        coEvery { trackTagDao.getTrackIdsByTags(listOf("90s")) } returns emptyList()

        val result = generator.generate(recipe(genres = "shoegaze", from = 1990, to = 1999))

        assertEquals(emptyList<Long>(), result.map { it.id })
    }

    @Test fun `years keep the fitting songs tagged with the decade`() = runTest {
        coEvery { trackTagDao.getTrackIdsByTags(listOf("90s")) } returns listOf(2L, 3L)

        val result = generator.generate(recipe(genres = "shoegaze", from = 1990, to = 1999))

        assertEquals(listOf(2L), result.map { it.id })
    }

    @Test fun `a mix that only sounds like some songs takes those artists' library songs`() = runTest {
        val result = generator.generate(
            recipe(genres = "").copy(seedTracksJson = """[{"artist":"Artist 3","title":"Elsewhere"},{"artist":"artist 5","title":"x"}]"""),
        )

        assertEquals(setOf(3L, 5L), result.map { it.id }.toSet())
    }

    @Test fun `in Stream only the listener's songs are the library's, downloaded or not`() = runTest {
        val streaming = MixGenerator(
            trackDao, trackTagDao, listeningEventDao,
            mockk<DiscoveryQueueDao>(relaxed = true), mockk<BlocklistGuard>(relaxed = true), mockk<TrackSkipEventDao>(relaxed = true),
            streamSwitch(streamOnly = true),
        )
        // Nothing is downloaded; the library lists songs 2 and 3.
        coEvery { trackDao.getMixPoolDownloaded() } returns emptyList()
        trackDao.stubLibrary(listOf(track(2), track(3)), streamOnly = true)

        assertEquals(listOf(2L), streaming.fitsInLibrary(recipe(genres = "shoegaze")).map { it.id })
        assertEquals(emptyList<Long>(), generator.fitsInLibrary(recipe(genres = "shoegaze")).map { it.id })
    }

    @Test fun `an artist left out has no song in the mix, nor in its count`() = runTest {
        val without = recipe(genres = "shoegaze").copy(leaveOutJson = MixPicks.leaveOutJson(listOf("ARTIST 2")))

        assertEquals(setOf(1L, 4L, 6L), generator.generate(without).map { it.id }.toSet())
        assertEquals(setOf(1L, 4L, 6L), generator.fitsInLibrary(without).map { it.id }.toSet())
    }

    private fun own(id: Long, vararg t: Pair<String, Float>) =
        t.map { TrackTagEntity(trackId = id, tag = it.first, weight = it.second, source = TrackTagEntity.SOURCE_TRACK, fetchedAt = 0L) }

    private fun artist(id: Long, vararg t: Pair<String, Float>) =
        t.map { TrackTagEntity(trackId = id, tag = it.first, weight = it.second, source = TrackTagEntity.SOURCE_ARTIST, fetchedAt = 0L) }

    private fun recipe(genres: String, moods: String = "", blend: Boolean = false, from: Int? = null, to: Int? = null) =
        StashMixRecipeEntity(
            id = 1L,
            name = "Fit",
            includeTagsCsv = genres,
            moodKeysCsv = moods,
            eraStartYear = from,
            eraEndYear = to,
            discoveryRatio = 0f,
            targetLength = 10,
            freshnessWindowDays = 0,
            seedStrategy = "TAG_GRAPH",
            algo = 2,
            blend = blend,
        )

    private fun track(id: Long) = TrackEntity(
        id = id,
        title = "Track $id",
        artist = "Artist $id",
        canonicalTitle = "track $id",
        canonicalArtist = "artist $id",
        isDownloaded = true,
        dateAdded = Instant.now(),
    )
}
