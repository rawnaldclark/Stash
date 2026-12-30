package com.stash.core.data.radio

import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.library.RenamedSongs
import com.stash.core.data.prefs.RadioEnginePreference
import com.stash.core.model.Track
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RadioEngines] is the only place that decides which engine builds a station, and its
 * rules all exist so a second engine can never make a station worse than having none: an
 * engine that isn't in the build, one that can't serve yet, one whose start throws, and one
 * that answers with nothing must all land on the Stash engine instead of on "couldn't find
 * similar songs".
 */
class RadioEnginesTest {

    private fun engine(
        id: RadioEngineId,
        available: Boolean = true,
        tracks: List<Track> = emptyList(),
        failure: Exception? = null,
    ): RadioEngine = object : RadioEngine {
        override val id: RadioEngineId = id
        override suspend fun available(): Boolean = available
        override suspend fun start(seed: RadioSeed): Pair<RadioStation, List<Track>> {
            failure?.let { throw it }
            return object : RadioStation {
                override suspend fun nextBatch(): List<Track> = emptyList()
            } to tracks
        }
    }

    private fun preference(id: RadioEngineId): RadioEnginePreference = object : RadioEnginePreference {
        override val engine = flowOf(id)
        override suspend fun current(): RadioEngineId = id
        override suspend fun setEngine(id: RadioEngineId) = Unit
    }

    private fun track(videoId: String) = Track(id = 1L, title = videoId, artist = "A", youtubeId = videoId)

    /** "Starlings" by Elbow, which the listener calls "Birds Test" by Nobody Test. */
    private val renamedRow = TrackEntity(id = 7, title = "Birds Test", artist = "Nobody Test", albumArtUrl = "https://art/mine")
    private val renamed = mockk<RenamedSongs> {
        coEvery { all() } returns listOf(RenamedSongs.Renamed(renamedRow, cameAs = renamedRow.copy(title = "Starlings", artist = "Elbow")))
    }

    /** An engine that keeps what it was asked for, and finds [songs] for a song by Elbow only. */
    private fun knowsElbow(asked: MutableList<RadioSeed>, songs: List<Track>, after: List<Track> = emptyList()) = object : RadioEngine, RadioPreviewer {
        override val id = RadioEngineId.STASH
        override suspend fun start(seed: RadioSeed): Pair<RadioStation, List<Track>> {
            asked += seed
            val first = (seed as? RadioSeed.Many)?.first() ?: seed
            return object : RadioStation {
                override suspend fun nextBatch(): List<Track> = after
            } to if ((first as RadioSeed.Song).artist == "Elbow") songs else emptyList()
        }
        override suspend fun preview(seed: RadioSeed): RadioPreview {
            asked += seed
            return RadioPreview(emptyList(), emptyList())
        }
    }

    /**
     * Pixel 5, Dec 28: "Starlings" by Elbow, renamed "Birds Test" by Nobody Test, was followed by Nigerian pop. The engines
     * are asked by the names it came with, and the song itself comes back as the library has it.
     */
    @Test
    fun `a renamed song starts the station of the song it came as`() = runTest {
        val asked = mutableListOf<RadioSeed>()
        val itself = Track(id = 99, title = "Starlings", artist = "Elbow", youtubeId = "yt1")
        val next = Track(id = 100, title = "Grounds for Divorce", artist = "Elbow", youtubeId = "yt2")
        val engines = RadioEngines(setOf(knowsElbow(asked, listOf(itself, next), after = listOf(itself))), preference(RadioEngineId.STASH), renamed)

        val seed = RadioSeed.Song("Birds Test", "Nobody Test")
        engines.preview(seed)
        val (station, songs) = engines.start(seed)

        // The sheet's preview and the start ask for one seed, or the station shown isn't the one that plays.
        assertEquals(listOf(RadioSeed.Song("Starlings", "Elbow"), RadioSeed.Song("Starlings", "Elbow")), asked)
        assertEquals(listOf(7L to "Birds Test", 100L to "Grounds for Divorce"), songs.map { it.id to it.title })
        assertEquals("Nobody Test", songs.first().artist)
        assertEquals("https://art/mine", songs.first().albumArtUrl)
        assertEquals(listOf(7L), station.nextBatch().map { it.id })
    }

    @Test
    fun `a renamed song among several seeds is asked for as it came, the others as they are`() = runTest {
        val asked = mutableListOf<RadioSeed>()
        val engines = RadioEngines(setOf(knowsElbow(asked, listOf(track("yt2")))), preference(RadioEngineId.STASH), renamed)
        val many = RadioSeed.Many(listOf(RadioSeed.Song("birds test", "nobody test"), RadioSeed.Song("T", "A")), label = "Mine")

        engines.start(many)
        assertEquals(listOf<RadioSeed>(many.copy(songs = listOf(RadioSeed.Song("Starlings", "Elbow"), RadioSeed.Song("T", "A")))), asked)
    }

    /** "Song (Official Video)" by some channel, put right by the listener: when the first names lead nowhere, theirs may. */
    @Test
    fun `the listener's names are asked when the first ones find nothing`() = runTest {
        val asked = mutableListOf<RadioSeed>()
        val row = TrackEntity(id = 8, title = "Starlings", artist = "Elbow")
        val putRight = mockk<RenamedSongs> {
            coEvery { all() } returns listOf(RenamedSongs.Renamed(row, cameAs = row.copy(title = "starlings hq", artist = "somechannel")))
        }
        val engines = RadioEngines(setOf(knowsElbow(asked, listOf(track("yt2")))), preference(RadioEngineId.STASH), putRight)

        assertEquals(listOf("yt2"), engines.start(RadioSeed.Song("Starlings", "Elbow")).second.map { it.youtubeId })
        assertEquals(listOf<RadioSeed>(RadioSeed.Song("starlings hq", "somechannel"), RadioSeed.Song("Starlings", "Elbow")), asked)
    }

    /**
     * A dead cookie is only discovered by asking: `available()` said yes, the start came back
     * empty, and the listener should still get a station.
     */
    @Test
    fun `a chosen engine that answers with nothing falls back to Stash`() = runTest {
        val stash = engine(RadioEngineId.STASH, tracks = listOf(track("stash1")))
        val yt = engine(RadioEngineId.YOUTUBE_MUSIC, tracks = emptyList())
        val engines = RadioEngines(setOf(stash, yt), preference(RadioEngineId.YOUTUBE_MUSIC))

        assertEquals(listOf("stash1"), engines.start(RadioSeed.Song("T", "A")).second.map { it.youtubeId })
    }

    /** A changed response that throws is the same case as an empty one, from the listener's side. */
    @Test
    fun `a chosen engine that throws falls back to Stash`() = runTest {
        val stash = engine(RadioEngineId.STASH, tracks = listOf(track("stash1")))
        val yt = engine(RadioEngineId.YOUTUBE_MUSIC, failure = IllegalStateException("YouTube changed shape"))
        val engines = RadioEngines(setOf(stash, yt), preference(RadioEngineId.YOUTUBE_MUSIC))

        assertEquals(listOf("stash1"), engines.start(RadioSeed.Song("T", "A")).second.map { it.youtubeId })
    }

    /** The Stash engine has no second graph to ask, so its own miss is the answer. */
    @Test
    fun `a Stash miss is not retried`() = runTest {
        var stashCalls = 0
        val stash = object : RadioEngine {
            override val id = RadioEngineId.STASH
            override suspend fun start(seed: RadioSeed): Pair<RadioStation, List<Track>> {
                stashCalls++
                return object : RadioStation {
                    override suspend fun nextBatch(): List<Track> = emptyList()
                } to emptyList()
            }
        }
        val engines = RadioEngines(setOf(stash), preference(RadioEngineId.STASH))

        assertTrue(engines.start(RadioSeed.Song("T", "A")).second.isEmpty())
        assertEquals(1, stashCalls)
    }

    /**
     * Cancellation is not a miss. A station abandoned because the listener started something
     * else must end, not quietly become a Stash station.
     */
    @Test(expected = kotlinx.coroutines.CancellationException::class)
    fun `a cancelled start is not swallowed`() = runTest {
        val stash = engine(RadioEngineId.STASH, tracks = listOf(track("stash1")))
        val yt = engine(RadioEngineId.YOUTUBE_MUSIC, failure = kotlinx.coroutines.CancellationException("gone"))
        val engines = RadioEngines(setOf(stash, yt), preference(RadioEngineId.YOUTUBE_MUSIC))

        engines.start(RadioSeed.Song("T", "A"))
    }

    /** The default is YouTube Music, but a build without the extension has only the Stash engine. */
    @Test
    fun `an absent chosen engine falls back to Stash`() = runTest {
        val stash = engine(RadioEngineId.STASH)
        val engines = RadioEngines(setOf(stash), preference(RadioEngineId.YOUTUBE_MUSIC))
        assertEquals(RadioEngineId.STASH, engines.active().id)
    }

    @Test
    fun `the chosen engine wins when it is bound and available`() = runTest {
        val stash = engine(RadioEngineId.STASH)
        val yt = engine(RadioEngineId.YOUTUBE_MUSIC)
        val engines = RadioEngines(setOf(stash, yt), preference(RadioEngineId.YOUTUBE_MUSIC))
        assertEquals(RadioEngineId.YOUTUBE_MUSIC, engines.active().id)
    }

    /** No linked account (or a dead cookie): the default must not mean "couldn't start radio". */
    @Test
    fun `a bound but unavailable engine falls back to Stash`() = runTest {
        val stash = engine(RadioEngineId.STASH)
        val yt = engine(RadioEngineId.YOUTUBE_MUSIC, available = false)
        val engines = RadioEngines(setOf(stash, yt), preference(RadioEngineId.YOUTUBE_MUSIC))
        assertEquals(RadioEngineId.STASH, engines.active().id)
    }

    /** Choosing Stash explicitly must not be overridden by a YouTube Music engine that happens to be available. */
    @Test
    fun `an explicit Stash choice stays on Stash`() = runTest {
        val stash = engine(RadioEngineId.STASH)
        val yt = engine(RadioEngineId.YOUTUBE_MUSIC)
        val engines = RadioEngines(setOf(stash, yt), preference(RadioEngineId.STASH))
        assertEquals(RadioEngineId.STASH, engines.active().id)
    }

    @Test
    fun `all lists the bound engines in a stable order`() = runTest {
        val engines = RadioEngines(
            setOf(engine(RadioEngineId.YOUTUBE_MUSIC), engine(RadioEngineId.STASH)),
            preference(RadioEngineId.STASH),
        )
        assertEquals(listOf(RadioEngineId.STASH, RadioEngineId.YOUTUBE_MUSIC), engines.all().map { it.id })
    }

    /** Radio v2: a seed v2 can't place is worth asking Classic about before saying there is nothing similar. */
    @Test
    fun `a Stash miss is asked of Classic`() = runTest {
        val stash = engine(RadioEngineId.STASH)
        val classic = engine(RadioEngineId.CLASSIC, tracks = listOf(track("classic1")))
        val engines = RadioEngines(setOf(stash, classic), preference(RadioEngineId.STASH))

        assertEquals(listOf("classic1"), engines.start(RadioSeed.Artist("A")).second.map { it.youtubeId })
    }

    /** YouTube Music, then Stash, then Classic: the listener gets a station if any engine has one. */
    @Test
    fun `a YouTube miss tries Stash, then Classic`() = runTest {
        val yt = engine(RadioEngineId.YOUTUBE_MUSIC)
        val stash = engine(RadioEngineId.STASH, failure = IllegalStateException("no neighbours"))
        val classic = engine(RadioEngineId.CLASSIC, tracks = listOf(track("classic1")))
        val engines = RadioEngines(setOf(yt, stash, classic), preference(RadioEngineId.YOUTUBE_MUSIC))

        assertEquals(listOf("classic1"), engines.start(RadioSeed.Song("T", "A")).second.map { it.youtubeId })
    }

    /** Choosing Classic in Settings gets Classic. */
    @Test
    fun `Classic serves when chosen`() = runTest {
        val engines = RadioEngines(
            setOf(engine(RadioEngineId.STASH), engine(RadioEngineId.CLASSIC)),
            preference(RadioEngineId.CLASSIC),
        )
        assertEquals(RadioEngineId.CLASSIC, engines.active().id)
        assertEquals(listOf(RadioEngineId.STASH, RadioEngineId.CLASSIC), engines.all().map { it.id })
    }

    /** `single` is how hand-built players and station tests get an engine with no store. */
    @Test
    fun `single serves the one engine it was given`() = runTest {
        val engines = RadioEngines.single(engine(RadioEngineId.STASH))
        assertEquals(RadioEngineId.STASH, engines.active().id)
        assertNull(engines.of(RadioEngineId.YOUTUBE_MUSIC))
    }
}
