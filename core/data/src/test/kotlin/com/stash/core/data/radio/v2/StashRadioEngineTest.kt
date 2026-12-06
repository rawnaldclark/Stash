package com.stash.core.data.radio.v2

import com.stash.core.data.db.dao.TitledVideo
import com.stash.core.data.db.dao.TrackBlocklistDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.dao.TrackSkipEventDao
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmSimilarArtist
import com.stash.core.data.lastfm.LastFmSimilarTrack
import com.stash.core.data.lastfm.LastFmTopTrack
import com.stash.core.data.prefs.RadioDepthPreference
import com.stash.core.data.radio.RadioSeed
import com.stash.core.data.recs.ArtistFamilies
import com.stash.core.data.recs.ArtistFamily
import com.stash.core.data.recs.ArtistKey
import com.stash.core.data.recs.Freshness
import com.stash.core.data.recs.SongKey
import com.stash.core.model.Track
import com.stash.data.ytmusic.CanonicalMatch
import com.stash.data.ytmusic.RadioQueuePage
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.model.ArtistProfile
import com.stash.data.ytmusic.model.ArtistSummary
import com.stash.data.ytmusic.model.SearchAllResults
import com.stash.data.ytmusic.model.SearchResultSection
import com.stash.data.ytmusic.model.TrackSummary
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate

/**
 * The radio v2 engine against fakes shaped like Last.fm's and YouTube's answers. Each test is one of the measured v1
 * problems (design 2026-12-04), checked as a rule rather than as one example.
 */
class StashRadioEngineTest {

    private val lastFm = mockk<LastFmApiClient>()
    private val yt = mockk<YTMusicApiClient>()
    private val families = mockk<ArtistFamilies>()
    private val freshness = mockk<Freshness>()
    private val skips = mockk<TrackSkipEventDao>()
    private val blocklist = mockk<TrackBlocklistDao>()
    private val tracks = mockk<TrackDao>()
    private var depth = RadioDepth.MIXED
    private val depthPreference = object : RadioDepthPreference {
        override suspend fun depth(): RadioDepth = depth
        override suspend fun setDepth(depth: RadioDepth) { this@StashRadioEngineTest.depth = depth }
    }

    private val doomAliases = listOf("Viktor Vaughn", "King Geedorah", "Madvillain", "DANGERDOOM", "JJ DOOM", "NehruvianDOOM")
    private val doomFamily = ArtistFamily(
        ArtistKey.of("MF DOOM"),
        (listOf("MF DOOM") + doomAliases).flatMap { ArtistKey.creditKeys(it) }.toSet(),
        fromMusicBrainz = true,
    )
    private var heard: Map<String, Long> = emptyMap()
    private var skipped: Map<String, Int> = emptyMap()

    private fun similar(names: List<String>) = Result.success(names.mapIndexed { i, n -> LastFmSimilarArtist(n, 1f - i * 0.009f) })

    @Before fun setUp() {
        // MF DOOM's real opening (12-04): his own other names first, then 100 others.
        coEvery { lastFm.getSimilarArtists("MF DOOM", any()) } returns similar(doomAliases + (1..100).map { "Artist $it" })
        coEvery { lastFm.getSimilarArtists("Nobody Knows", any()) } returns Result.success(emptyList())
        coEvery { lastFm.getSimilarTracks(any(), any(), any()) } returns Result.success(emptyList())
        coEvery { lastFm.getArtistTopTracks(any(), any()) } answers {
            val a = firstArg<String>()
            Result.success((1..50).map { LastFmTopTrack(a, "$a song $it", 1000 - it) })
        }
        coEvery { lastFm.getArtistTopTags(any()) } returns Result.success(emptyList())
        coEvery { yt.searchCanonicalMatch(any(), any()) } answers {
            CanonicalMatch("v" + "${firstArg<String>()}|${secondArg<String>()}".hashCode(), null)
        }
        coEvery { yt.resolveArtist(any()) } returns null
        coEvery { yt.getRelatedSongs(any()) } returns null
        coEvery { yt.searchAll(any()) } returns SearchAllResults(emptyList())
        coEvery { yt.startRadio(any(), any(), any()) } returns null
        coEvery { tracks.youtubeVideosByArtist(any(), any()) } returns emptyList()
        coEvery { families.within(any(), any()) } answers { familyOf(firstArg()) }
        coEvery { families.known(any()) } answers { familyOf(firstArg()) }
        coEvery { freshness.heard(any()) } answers { heard }
        coEvery { freshness.earlySkippedArtists(any()) } answers { skipped }
        coEvery { skips.getEarlySkipBannedCanonicalKeys(any(), any(), any()) } returns emptyList()
        coEvery { blocklist.getAllKeys() } returns emptyList()
        coEvery { blocklist.getAllYoutubeIds() } returns emptyList()
    }

    private fun familyOf(name: String): ArtistFamily = if (name in doomFamily) doomFamily else ArtistFamily.byName(name)

    private fun engine(day: LocalDate = LocalDate.of(2026, 12, 5)) =
        StashRadioEngine(lastFm, yt, families, freshness, skips, blocklist, depthPreference, tracks).also { it.today = { day } }

    private suspend fun first36(seed: RadioSeed, day: LocalDate = LocalDate.of(2026, 12, 5)): List<Track> {
        val (station, first) = engine(day).start(seed)
        return first + station.nextBatch() + station.nextBatch()
    }

    @Test fun `the seed's other names are never new artists`() = runTest {
        val songs = first36(RadioSeed.Artist("MF DOOM"))
        assertEquals(36, songs.size)
        assertTrue(songs.none { it.artist in doomAliases })
    }

    @Test fun `the seed takes the first place and 1 in 6 after, not every other`() = runTest {
        val (_, opening) = engine().start(RadioSeed.Artist("MF DOOM"))
        assertEquals(StashRadioEngine.FIRST_BATCH, opening.size)
        assertEquals("MF DOOM", opening.first().artist)
        assertEquals(2, opening.count { it.artist == "MF DOOM" })
    }

    @Test fun `the opening has at least 8 artists, none twice within 8 songs`() = runTest {
        val songs = first36(RadioSeed.Artist("MF DOOM"))
        assertTrue(songs.take(12).map { it.artist }.toSet().size >= 8)
        // The seed's own places are fixed (first, then 1 in 6); every other artist is spaced out.
        songs.windowed(StationPlan.ARTIST_GAP).forEach { w ->
            val others = w.map { it.artist }.filter { it != "MF DOOM" }
            assertEquals(others, others.distinct())
        }
    }

    @Test fun `the same station opens the same all day and differently tomorrow`() = runTest {
        val today = LocalDate.of(2026, 12, 5)
        val a = engine(today).start(RadioSeed.Artist("MF DOOM")).second.map { it.youtubeId }
        val b = engine(today).start(RadioSeed.Artist("MF DOOM")).second.map { it.youtubeId }
        val c = engine(today.plusDays(1)).start(RadioSeed.Artist("MF DOOM")).second.map { it.youtubeId }
        assertEquals(a, b)
        assertNotEquals(a, c)
    }

    @Test fun `songs heard in the last 14 days are left out`() = runTest {
        val before = first36(RadioSeed.Artist("MF DOOM")).filter { it.artist != "MF DOOM" }
        heard = before.associate { SongKey.of(it.artist, it.title) to 1L }
        val after = first36(RadioSeed.Artist("MF DOOM"))
        val keys = after.map { SongKey.of(it.artist, it.title) }.toSet()
        assertTrue(heard.keys.none { it in keys })
    }

    @Test fun `an artist skipped early twice is gone from the rest of the station`() = runTest {
        val (station, opening) = engine().start(RadioSeed.Artist("MF DOOM"))
        val victim = opening.first { it.artist != "MF DOOM" }.artist
        skipped = mapOf(ArtistKey.of(victim) to Freshness.DROP_AFTER_SKIPS)
        val later = station.nextBatch() + station.nextBatch() + station.nextBatch()
        assertTrue(later.none { it.artist == victim })
    }

    @Test fun `an artist Last_fm doesn't know gets YouTube Music's related artists`() = runTest {
        val related = (1..12).map { ArtistSummary("R$it", "Related $it", null) }
        coEvery { yt.resolveArtist("Nobody Knows") } returns ArtistSummary("NK", "Nobody Knows", null)
        coEvery { yt.getArtistPage("NK") } returns ArtistProfile(
            id = "NK", name = "Nobody Knows", avatarUrl = null, subscribersText = null,
            popular = emptyList(), albums = emptyList(), singles = emptyList(), related = related,
        )
        val (_, opening) = engine().start(RadioSeed.Artist("Nobody Knows"))
        assertEquals(StashRadioEngine.FIRST_BATCH, opening.size)
        assertTrue(opening.count { it.artist.startsWith("Related ") } >= 8)
    }

    @Test fun `an uploader's name nobody knows gets the station YouTube plays after its songs`() = runTest {
        // "JotaGrunge" is a channel that uploads other bands' songs: no similar artists, no page, no tags.
        coEvery { lastFm.getSimilarArtists("JotaGrunge", any()) } returns Result.success(emptyList())
        coEvery { tracks.youtubeVideosByArtist("JotaGrunge", any()) } returns listOf(TitledVideo("Pearl Jam - Garden", "lEV9XgrdkPg"))
        val radio = listOf(TrackSummary("lEV9XgrdkPg", "Garden", "JotaGrunge", null, 0.0, null)) +
            (1..30).map { TrackSummary("radiovid%03d".format(it), "Radio song $it", "Grunge band $it", null, 0.0, null) }
        coEvery { yt.startRadio("lEV9XgrdkPg", any(), any()) } returns RadioQueuePage(radio, null)
        val songs = first36(RadioSeed.Artist("JotaGrunge"))
        assertEquals(36, songs.size)
        assertTrue(songs.take(12).map { it.artist }.toSet().size >= 8)
        // The radio named each song's video: those play as they are, with no search (an artist's later songs are its top ones).
        assertTrue(songs.count { it.artist.startsWith("Grunge band ") } >= 28)
        assertTrue(songs.count { it.youtubeId!!.startsWith("radiovid") } >= 20)
    }

    @Test fun `a station grown from YouTube's radio opens the same all day, though the radio answers differently`() = runTest {
        coEvery { lastFm.getSimilarArtists("JotaGrunge", any()) } returns Result.success(emptyList())
        coEvery { tracks.youtubeVideosByArtist("JotaGrunge", any()) } returns listOf(TitledVideo("Pearl Jam - Garden", "lEV9XgrdkPg"))
        var asked = 0
        coEvery { yt.startRadio("lEV9XgrdkPg", any(), any()) } answers {
            val n = asked++
            RadioQueuePage((1..30).map { TrackSummary("radio%d_%03d".format(n, it), "Song $n $it", "Band $n $it", null, 0.0, null) }, null)
        }
        val one = engine()
        val a = one.start(RadioSeed.Artist("JotaGrunge")).second.map { it.youtubeId }
        val b = one.start(RadioSeed.Artist("JotaGrunge")).second.map { it.youtubeId }
        assertEquals(a, b)
        assertEquals(1, asked)
        assertEquals("lEV9XgrdkPg", a.first())
    }

    @Test fun `a name written without its accents finds the songs credited with them`() = runTest {
        coEvery { lastFm.getSimilarArtists("UgurOzturk", any()) } returns Result.failure(java.io.IOException("unknown artist"))
        coEvery { lastFm.getArtistTopTracks("UgurOzturk", any()) } returns Result.failure(java.io.IOException("unknown artist"))
        coEvery { yt.searchAll("UgurOzturk") } returns SearchAllResults(
            listOf(
                SearchResultSection.Songs(
                    listOf(
                        TrackSummary("stranger001", "HOME PARTY", "Jefe, Tepki", null, 0.0, null),
                        TrackSummary("ugursong001", "PASA", "Uğur Öztürk", null, 0.0, null),
                    ),
                ),
            ),
        )
        coEvery { yt.startRadio("ugursong001", any(), any()) } returns
            RadioQueuePage((1..30).map { TrackSummary("radiovid%03d".format(it), "Radio song $it", "Rapper $it", null, 0.0, null) }, null)
        val (_, opening) = engine().start(RadioSeed.Artist("UgurOzturk"))
        assertTrue(opening.count { it.artist.startsWith("Rapper ") } >= 8)
        // The artist's own song opens the station, though Last.fm lists none: YouTube named it.
        assertEquals("ugursong001", opening.first().youtubeId)
    }

    @Test fun `one artist's lookup failing on a restart changes that place only`() = runTest {
        val seed = RadioSeed.Artist("MF DOOM")
        val whole = engine().start(seed).second
        val lost = whole.first { it.artist != "MF DOOM" }.artist
        coEvery { lastFm.getArtistTopTracks(lost, any()) } returns Result.failure(java.io.IOException("no answer"))
        val again = engine().start(seed).second
        assertTrue(again.none { it.artist == lost })
        // Every other artist plays the song it played before.
        val before = whole.filter { it.artist != lost && it.artist != "MF DOOM" }.associate { it.artist to it.title }
        again.filter { it.artist in before }.forEach { assertEquals(before[it.artist], it.title) }
        assertTrue(again.count { it.artist in before } >= whole.size - 3)
    }

    @Test fun `a station from several songs leads with artists near all of them`() = runTest {
        // Three seeds whose neighbour lists share one artist each further down: "Shared" is near all three.
        for (seed in listOf("Slowdive", "Mazzy Star", "Cocteau Twins")) {
            coEvery { lastFm.getSimilarArtists(seed, any()) } returns
                similar((1..10).map { "$seed friend $it" } + "Shared" + (11..50).map { "$seed friend $it" })
        }
        val seed = RadioSeed.Many(
            songs = listOf(
                RadioSeed.Song("Alison", "Slowdive"),
                RadioSeed.Song("Fade Into You", "Mazzy Star"),
                RadioSeed.Song("Heaven or Las Vegas", "Cocteau Twins"),
            ),
            label = "Alison + 2 more",
        )
        val (_, opening) = engine().start(seed)
        assertEquals("Alison", opening.first().title)
        assertTrue(opening.take(4).any { it.artist == "Shared" })
    }

    @Test fun `a playlist's songs come back in its seed places`() = runTest {
        coEvery { lastFm.getSimilarArtists(any(), any()) } returns similar((1..60).map { "Neighbour $it" })
        val playlist = (1..8).map { RadioSeed.Song("Song $it", "Band $it") }
        val songs = first36(RadioSeed.Many(playlist, label = "Road trip"))
        assertEquals("Song 1", songs.first().title)
        assertTrue(songs.count { it.title.startsWith("Song ") } >= 4)
    }

    @Test fun `the preview shows the songs after the seed's own, and start plays that same station`() = runTest {
        val engine = engine()
        val seed = RadioSeed.Song("Doomsday", "MF DOOM")
        val preview = engine.preview(seed)
        assertEquals(StashRadioEngine.PREVIEW_SONGS, preview.firstUp.size)
        assertTrue(preview.firstUp.none { it.track.artist == "MF DOOM" })
        assertTrue(preview.firstUp.all { it.near == listOf("MF DOOM") })
        assertEquals(StashRadioEngine.LEANS, preview.leans.size)
        assertTrue(preview.leans.none { it in doomAliases })

        val (_, opening) = engine.start(seed)
        assertEquals("Doomsday", opening.first().title)
        val afterSeed = opening.filterNot { it.artist == "MF DOOM" }.take(StashRadioEngine.PREVIEW_SONGS)
        assertEquals(preview.firstUp.map { it.track.youtubeId }, afterSeed.map { it.youtubeId })
        // Built once for the preview and reused by start: one similar-artists lookup, not two.
        io.mockk.coVerify(exactly = 1) { lastFm.getSimilarArtists("MF DOOM", any()) }
    }

    @Test fun `a preview is not played for another seed or another depth`() = runTest {
        coEvery { lastFm.getSimilarArtists("Slowdive", any()) } returns similar((1..60).map { "Shoegazer $it" })
        val engine = engine()
        engine.preview(RadioSeed.Artist("MF DOOM"))
        val (_, other) = engine.start(RadioSeed.Artist("Slowdive"))
        assertEquals("Slowdive", other.first().artist)
        assertTrue(other.none { it.artist.startsWith("Artist ") })

        engine.preview(RadioSeed.Artist("MF DOOM"))
        depth = RadioDepth.FAR
        engine.start(RadioSeed.Artist("MF DOOM"))
        // Mixed for the preview, then Far out for the start: the station was built again.
        io.mockk.coVerify(exactly = 3) { lastFm.getSimilarArtists("MF DOOM", any()) }
    }
}
