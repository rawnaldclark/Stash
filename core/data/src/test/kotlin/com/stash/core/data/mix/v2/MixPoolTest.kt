package com.stash.core.data.mix.v2

import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmSimilarTrack
import com.stash.core.data.lastfm.LastFmTag
import com.stash.core.data.lastfm.LastFmTopArtist
import com.stash.core.data.lastfm.LastFmTopTrack
import com.stash.core.data.library.RenamedSongs
import com.stash.core.data.musicbrainz.MusicBrainzClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class MixPoolTest {

    private val lastFm = mockk<LastFmApiClient>()
    private val mb = mockk<MusicBrainzClient>()
    private val pool = MixPool(lastFm, mb).also { it.today = { LocalDate.of(2026, 12, 6) } }

    private fun tags(vararg t: Pair<String, Float>) = t.map { LastFmTag(it.first, it.second) }
    private fun song(artist: String, title: String) = LastFmTopTrack(artist, title, 0)

    private fun nothingElse() {
        coEvery { lastFm.getTagTopTracks(any(), any(), any()) } returns Result.success(emptyList())
        coEvery { lastFm.getTagTopArtists(any(), any()) } returns Result.success(emptyList())
        coEvery { lastFm.getArtistTopTracks(any(), any()) } returns Result.success(emptyList())
        coEvery { lastFm.getArtistTopTags(any()) } returns Result.success(emptyList())
        coEvery { lastFm.getTrackTopTags(any(), any()) } returns Result.success(emptyList())
    }

    private fun recordings(vararg r: Triple<String, String, String>): JsonObject =
        Json.parseToJsonElement(
            """{"recordings":[""" + r.joinToString(",") { (artist, title, date) ->
                """{"score":100,"title":"$title","first-release-date":"$date","artist-credit":[{"name":"$artist"}]}"""
            } + "]}",
        ).jsonObject

    @Test
    fun `a mix of two genres keeps only the songs that are both`() = runTest {
        nothingElse()
        coEvery { lastFm.getTagTopTracks("shoegaze", any()) } returns
            Result.success(listOf(song("Slowdive", "Alison"), song("Ride", "Vapour Trail")))
        coEvery { lastFm.getTagTopTracks("dream pop", any()) } returns
            Result.success(listOf(song("Beach House", "Space Song"), song("Slowdive", "When the Sun Hits")))
        coEvery { lastFm.getArtistTopTags("Slowdive") } returns Result.success(tags("shoegaze" to 1f, "dream pop" to 0.7f))
        coEvery { lastFm.getArtistTopTags("Ride") } returns Result.success(tags("shoegaze" to 1f, "britpop" to 0.4f))
        coEvery { lastFm.getArtistTopTags("Beach House") } returns Result.success(tags("dream pop" to 1f, "indie" to 0.6f))
        val both = tags("shoegaze" to 1f, "dream pop" to 0.8f, "90s" to 0.3f)
        coEvery { lastFm.getTrackTopTags("Slowdive", "Alison") } returns Result.success(both)
        coEvery { lastFm.getTrackTopTags("Slowdive", "When the Sun Hits") } returns Result.success(both)
        coEvery { lastFm.getTrackTopTags("Ride", "Vapour Trail") } returns
            Result.success(tags("shoegaze" to 1f, "britpop" to 0.5f, "90s" to 0.3f))
        coEvery { lastFm.getTrackTopTags("Beach House", "Space Song") } returns
            Result.success(tags("dream pop" to 1f, "indie" to 0.5f, "2015" to 0.3f))

        val built = pool.build(MixPicks(genres = listOf("shoegaze", "dream pop")))

        assertEquals(setOf("Alison", "When the Sun Hits"), built.songs.map { it.title }.toSet())
        assertEquals(2, built.fitting)
        assertEquals(4, built.looked)
    }

    @Test
    fun `a blend takes turns between the genres`() = runTest {
        nothingElse()
        val dub = tags("dub" to 1f, "reggae" to 0.2f, "roots" to 0.2f)
        val jazz = tags("jazz" to 1f, "bebop" to 0.2f, "cool" to 0.2f)
        coEvery { lastFm.getTagTopTracks("dub", any()) } returns Result.success(listOf(song("King Tubby", "A"), song("Scientist", "B")))
        coEvery { lastFm.getTagTopTracks("jazz", any()) } returns Result.success(listOf(song("Miles Davis", "C"), song("Bill Evans", "D")))
        for (a in listOf("King Tubby", "Scientist")) {
            coEvery { lastFm.getArtistTopTags(a) } returns Result.success(dub)
            coEvery { lastFm.getTrackTopTags(a, any()) } returns Result.success(dub)
        }
        for (a in listOf("Miles Davis", "Bill Evans")) {
            coEvery { lastFm.getArtistTopTags(a) } returns Result.success(jazz)
            coEvery { lastFm.getTrackTopTags(a, any()) } returns Result.success(jazz)
        }

        val built = pool.build(MixPicks(genres = listOf("dub", "jazz"), blend = true))

        assertEquals(4, built.fitting)
        val isDub = built.songs.map { it.artist in setOf("King Tubby", "Scientist") }
        assertEquals(listOf(true, false, true, false), isDub)
    }

    @Test
    fun `a mix with years keeps only songs first released in them`() = runTest {
        nothingElse()
        val punk = tags("punk" to 1f, "punk rock" to 0.6f, "hardcore" to 0.3f)
        coEvery { lastFm.getTagTopArtists("punk", any()) } returns Result.success(listOf(LastFmTopArtist("Bad Religion", 0)))
        coEvery { lastFm.getArtistTopTags("Bad Religion") } returns Result.success(punk)
        coEvery { lastFm.getArtistTopTracks("Bad Religion", any()) } returns
            Result.success(listOf(song("Bad Religion", "Infected"), song("Bad Religion", "Suffer"), song("Bad Religion", "Sorrow")))
        coEvery { lastFm.getTrackTopTags("Bad Religion", any()) } returns Result.success(punk)
        // In the 1990s by the artist's recordings: Infected (1994) and a 1995 live recording of Suffer.
        coEvery { mb.searchRecordings(match { it.contains("firstreleasedate") }, any()) } returns
            recordings(Triple("Bad Religion", "Infected", "1994-08-30"), Triple("Bad Religion", "Suffer", "1995-01-01"))
        coEvery { mb.searchRecordings(match { it.contains("recording:\"Infected\"") }, any()) } returns
            recordings(Triple("Bad Religion", "Infected", "1994-08-30"))
        // The song itself first came out in 1988: the live recording does not make it a 1990s song.
        coEvery { mb.searchRecordings(match { it.contains("recording:\"Suffer\"") }, any()) } returns
            recordings(Triple("Bad Religion", "Suffer", "1995-01-01"), Triple("Bad Religion", "Suffer", "1988-09-08"))

        val built = pool.build(MixPicks(genres = listOf("punk"), years = 1990..1999))

        assertEquals(listOf("Infected"), built.songs.map { it.title })
        assertEquals(1994, built.songs.single().year)
        coVerify(exactly = 0) { lastFm.getTrackTopTags("Bad Religion", "Sorrow") }
    }

    @Test
    fun `a much-recorded song is dated by an older recording MusicBrainz has when asked outright`() = runTest {
        nothingElse()
        val jazz = tags("jazz" to 1f, "vocal jazz" to 0.6f, "swing" to 0.3f)
        coEvery { lastFm.getTagTopArtists("jazz", any()) } returns Result.success(listOf(LastFmTopArtist("Ella Fitzgerald", 0)))
        coEvery { lastFm.getArtistTopTags("Ella Fitzgerald") } returns Result.success(jazz)
        coEvery { lastFm.getArtistTopTracks("Ella Fitzgerald", any()) } returns
            Result.success(listOf(song("Ella Fitzgerald", "Summertime"), song("Ella Fitzgerald", "Misty")))
        coEvery { lastFm.getTrackTopTags("Ella Fitzgerald", any()) } returns Result.success(jazz)
        coEvery { mb.searchRecordings(match { it.contains("firstreleasedate") }, any()) } returns
            recordings(Triple("Ella Fitzgerald", "Summertime", "1964-01-01"), Triple("Ella Fitzgerald", "Misty", "1960-01-01"))
        // The first answer for each song holds only 1960s recordings...
        coEvery { mb.searchRecordings(match { it.contains("recording:\"Summertime\"") }, any()) } returns
            recordings(Triple("Ella Fitzgerald", "Summertime", "1964-01-01"))
        coEvery { mb.searchRecordings(match { it.contains("recording:\"Misty\"") }, any()) } returns
            recordings(Triple("Ella Fitzgerald", "Misty", "1960-01-01"))
        // ...but asked for anything before 1960, MusicBrainz has Summertime from 1957 and nothing for Misty.
        coEvery { mb.searchRecordings(match { it.contains("recording:\"Summertime\"") && it.contains("1000 TO 1959") }, any()) } returns
            recordings(Triple("Ella Fitzgerald", "Summertime", "1957-08-01"))
        coEvery { mb.searchRecordings(match { it.contains("recording:\"Misty\"") && it.contains("1000 TO 1959") }, any()) } returns
            recordings()

        val built = pool.build(MixPicks(genres = listOf("jazz"), years = 1960..1969))

        assertEquals(listOf("Misty"), built.songs.map { it.title })
    }

    @Test
    fun `a mix with years asks the artists MusicBrainz files under the genre in those years`() = runTest {
        nothingElse()
        val pop = tags("indie pop" to 1f, "indie" to 0.6f, "jangle pop" to 0.3f)
        coEvery { lastFm.getTagTopArtists("indie pop", any()) } returns Result.success(emptyList())
        coEvery { lastFm.getArtistTopTags("Orange Juice") } returns Result.success(pop)
        coEvery { lastFm.getArtistTopTracks("Orange Juice", any()) } returns Result.success(listOf(song("Orange Juice", "Rip It Up")))
        coEvery { lastFm.getTrackTopTags("Orange Juice", any()) } returns Result.success(pop)
        coEvery { mb.searchRecordings(match { it.contains("firstreleasedate") }, any()) } returns
            recordings(Triple("Orange Juice", "Rip It Up", "1982-11-01"))
        coEvery { mb.searchRecordings(match { it.contains("recording:\"Rip It Up\"") }, any()) } returns
            recordings(Triple("Orange Juice", "Rip It Up", "1982-11-01"))
        coEvery { mb.searchRecordings(match { it.contains("1000 TO 1979") }, any()) } returns recordings()

        val built = pool.build(MixPicks(genres = listOf("indie pop"), years = 1980..1989))

        assertEquals(listOf("Rip It Up"), built.songs.map { it.title })
        coVerify { mb.searchRecordings(match { it.startsWith("tag:\"indie pop\"") }, any()) }
    }

    @Test
    fun `a busy MusicBrainz is asked again instead of read as nothing found`() = runTest {
        nothingElse()
        val pop = tags("indie pop" to 1f, "indie" to 0.6f, "jangle pop" to 0.3f)
        coEvery { lastFm.getArtistTopTags("Orange Juice") } returns Result.success(pop)
        coEvery { lastFm.getArtistTopTracks("Orange Juice", any()) } returns Result.success(listOf(song("Orange Juice", "Rip It Up")))
        coEvery { lastFm.getTrackTopTags("Orange Juice", any()) } returns Result.success(pop)
        val answer = recordings(Triple("Orange Juice", "Rip It Up", "1982-11-01"))
        coEvery { mb.searchRecordings(match { it.contains("firstreleasedate") }, any()) } returns answer
        coEvery { mb.searchRecordings(match { it.startsWith("tag:") }, any()) } returnsMany listOf(null, answer)
        coEvery { mb.searchRecordings(match { it.contains("recording:\"Rip It Up\"") }, any()) } returnsMany listOf(null, null, answer)
        coEvery { mb.searchRecordings(match { it.contains("1000 TO 1979") }, any()) } returns recordings()

        val built = pool.build(MixPicks(genres = listOf("indie pop"), years = 1980..1989))

        assertEquals(listOf("Rip It Up"), built.songs.map { it.title })
    }

    @Test
    fun `a mix that sounds like some songs is the songs played alongside them, nearest to most first`() = runTest {
        nothingElse()
        coEvery { lastFm.getSimilarTracks("Mazzy Star", "Fade Into You", any()) } returns Result.success(
            listOf(LastFmSimilarTrack("Slowdive", "Alison", 0.9f), LastFmSimilarTrack("Low", "Words", 0.5f), LastFmSimilarTrack("Beach House", "Zebra", 0.4f)),
        )
        coEvery { lastFm.getSimilarTracks("Beach House", "Zebra", any()) } returns Result.success(
            listOf(LastFmSimilarTrack("Low", "Words", 0.8f), LastFmSimilarTrack("Grouper", "Heavy Water", 0.3f)),
        )

        val built = pool.build(MixPicks(seeds = listOf(Seed("Mazzy Star", "Fade Into You"), Seed("Beach House", "Zebra"))))

        // Words is beside both (0.25 + 0.4); Alison beside one (0.45); a seed is never its own neighbour.
        assertEquals(listOf("Words", "Alison", "Heavy Water"), built.songs.map { it.title })
    }

    @Test
    fun `a renamed seed is asked about by the names it came with, in the first songs and the full build`() = runTest {
        nothingElse()
        coEvery { lastFm.getSimilarTracks("Elbow", "Starlings", any()) } returns Result.success(
            listOf(LastFmSimilarTrack("Doves", "Kingdom of Rust", 0.9f), LastFmSimilarTrack("Elbow", "Starlings", 0.4f)),
        )
        val renamed = mockk<RenamedSongs> {
            coEvery { all() } returns listOf(RenamedSongs.Renamed(TrackEntity(id = 7, title = "Birds Test", artist = "Nobody Test"), cameAs = TrackEntity(id = 7, title = "Starlings", artist = "Elbow")))
        }
        val pool = MixPool(lastFm, mb, renamed).also { it.today = { LocalDate.of(2026, 12, 6) } }
        val picks = MixPicks(seeds = listOf(Seed("Nobody Test", "Birds Test")))

        // The song itself is not its own neighbour under its first names either.
        assertEquals(listOf("Kingdom of Rust"), pool.build(picks).songs.map { it.title })
        assertEquals(listOf("Kingdom of Rust"), pool.quick(picks).songs.map { it.title })
    }

    @Test
    fun `songs beside a seed still have to be the genre`() = runTest {
        nothingElse()
        coEvery { lastFm.getSimilarTracks("Mazzy Star", "Fade Into You", any()) } returns Result.success(
            listOf(LastFmSimilarTrack("Slowdive", "Alison", 0.9f), LastFmSimilarTrack("Low", "Words", 0.8f)),
        )
        coEvery { lastFm.getTrackTopTags("Slowdive", "Alison") } returns
            Result.success(tags("shoegaze" to 1f, "dream pop" to 0.8f, "indie" to 0.3f))
        coEvery { lastFm.getTrackTopTags("Low", "Words") } returns
            Result.success(tags("slowcore" to 1f, "indie" to 0.6f, "sad" to 0.3f))

        val built = pool.build(MixPicks(genres = listOf("shoegaze"), seeds = listOf(Seed("Mazzy Star", "Fade Into You"))))

        assertEquals(listOf("Alison"), built.songs.map { it.title })
    }

    @Test
    fun `a song with the mood that is not the genre stays out`() = runTest {
        nothingElse()
        coEvery { lastFm.getTagTopTracks("sad", any()) } returns Result.success(listOf(song("Radiohead", "No Surprises")))
        coEvery { lastFm.getTagTopArtists("hip-hop", any()) } returns Result.success(listOf(LastFmTopArtist("Atmosphere", 0)))
        coEvery { lastFm.getArtistTopTags("Radiohead") } returns Result.success(tags("alternative" to 1f, "rock" to 0.8f, "sad" to 0.1f))
        coEvery { lastFm.getArtistTopTags("Atmosphere") } returns Result.success(tags("hip-hop" to 1f, "underground hip-hop" to 0.7f))
        coEvery { lastFm.getArtistTopTracks("Atmosphere", any()) } returns Result.success(listOf(song("Atmosphere", "Yesterday")))
        coEvery { lastFm.getTrackTopTags("Atmosphere", "Yesterday") } returns
            Result.success(tags("hip-hop" to 1f, "sad" to 0.6f, "underground" to 0.3f))
        coEvery { lastFm.getTrackTopTags("Radiohead", "No Surprises") } returns
            Result.success(tags("alternative" to 1f, "sad" to 0.6f, "rock" to 0.5f))

        val built = pool.build(MixPicks(genres = listOf("hip-hop"), moods = listOf("melancholy")))

        assertEquals(listOf("Yesterday"), built.songs.map { it.title })
        assertTrue(built.songs.single().fit > 0.7f)
    }

    @Test
    fun `the first songs come from the genre's own list, without reading any artist`() = runTest {
        nothingElse()
        coEvery { lastFm.getTagTopTracks("shoegaze", any()) } returns
            Result.success(listOf(song("Slowdive", "Alison"), song("Oasis", "Wonderwall"), song("Ride", "Vapour Trail")))
        val shoegaze = tags("shoegaze" to 1f, "dream pop" to 0.5f, "90s" to 0.3f)
        coEvery { lastFm.getTrackTopTags("Slowdive", "Alison") } returns Result.success(shoegaze)
        coEvery { lastFm.getTrackTopTags("Ride", "Vapour Trail") } returns Result.success(shoegaze)
        coEvery { lastFm.getTrackTopTags("Oasis", "Wonderwall") } returns Result.success(tags("britpop" to 1f, "rock" to 0.8f, "90s" to 0.5f))

        val first = pool.quick(MixPicks(genres = listOf("shoegaze")))

        assertEquals(setOf("Alison", "Vapour Trail"), first.songs.map { it.title }.toSet())
        coVerify(exactly = 0) { lastFm.getArtistTopTags(any()) }
        coVerify(exactly = 0) { lastFm.getTagTopArtists(any(), any()) }
    }

    @Test
    fun `the first songs of a years mix leave out songs tagged with other years, and lead with the ones tagged with these`() = runTest {
        nothingElse()
        coEvery { mb.searchRecordings(any(), any()) } returns recordings()
        coEvery { lastFm.getTagTopTracks("punk", any()) } returns
            Result.success(listOf(song("Blink-182", "Dammit"), song("Ramones", "Blitzkrieg Bop"), song("Rancid", "Ruby Soho"), song("Green Day", "Basket Case")))
        coEvery { lastFm.getTrackTopTags("Green Day", "Basket Case") } returns Result.success(tags("punk" to 1f, "90s" to 0.6f, "rock" to 0.4f))
        coEvery { lastFm.getTrackTopTags("Ramones", "Blitzkrieg Bop") } returns Result.success(tags("punk" to 1f, "70s" to 0.6f, "90s" to 0.2f))
        coEvery { lastFm.getTrackTopTags("Rancid", "Ruby Soho") } returns Result.success(tags("punk" to 1f, "1995" to 0.3f, "ska punk" to 0.4f))
        // Nothing in its tags says when: MusicBrainz is asked, after the ones whose tags do.
        coEvery { lastFm.getTrackTopTags("Blink-182", "Dammit") } returns Result.success(tags("punk" to 1f, "pop punk" to 0.6f, "rock" to 0.4f))

        val first = pool.quick(MixPicks(genres = listOf("punk"), years = 1990..1999))

        assertEquals(setOf("Basket Case", "Ruby Soho"), first.songs.take(2).map { it.title }.toSet())
        assertEquals("Dammit", first.songs[2].title)
        assertEquals(3, first.songs.size)
    }

    @Test
    fun `a mix's first songs never wait, and the full build waits once a minute's worth of new reads is spent`() = runTest {
        nothingElse()
        var clock = 0L
        pool.now = { clock }
        coEvery { lastFm.getTagTopTracks("shoegaze", any()) } returns
            Result.success((1..MixPool.QUICK_READS).map { song("Artist $it", "Song $it") })
        // Every read takes a while, so each one counts as new.
        coEvery { lastFm.getTrackTopTags(any(), any()) } coAnswers { clock += 100; Result.success(tags("shoegaze" to 1f, "a" to 0.5f, "b" to 0.4f)) }
        val started = testScheduler.currentTime

        pool.quick(MixPicks(genres = listOf("shoegaze")), want = 1000)
        pool.quick(MixPicks(genres = listOf("shoegaze")), want = 1000)

        assertEquals("two mixes' first songs, one after the other, and no wait", started, testScheduler.currentTime)
        pool.build(MixPicks(genres = listOf("shoegaze")))
        assertTrue("the full build had to wait", testScheduler.currentTime > started)
    }

    @Test
    fun `a years mix's first songs are handed over only once MusicBrainz confirms the year`() = runTest {
        nothingElse()
        coEvery { mb.searchRecordings(any(), any()) } returns recordings()
        coEvery { lastFm.getTagTopTracks("rock", any()) } returns
            Result.success(listOf(song("Bon Jovi", "Livin' on a Prayer"), song("The Police", "Roxanne")))
        coEvery { lastFm.getTrackTopTags(any(), any()) } returns Result.success(tags("rock" to 1f, "80s" to 0.6f, "classic rock" to 0.4f))
        // One question for both songs' recordings in the years, one for any from before them.
        coEvery { mb.searchRecordings(match { it.startsWith("((recording:") && it.contains("1980 TO 1989") }, any()) } returns
            recordings(Triple("Bon Jovi", "Livin' on a Prayer", "1986-08-18"), Triple("The Police", "Roxanne", "1984-01-01"))
        coEvery { mb.searchRecordings(match { it.startsWith("((recording:") && it.contains("1000 TO 1979") }, any()) } returns
            recordings(Triple("The Police", "Roxanne", "1978-04-07"))
        val handed = ArrayList<MixPool.Song>()

        pool.firstFew(MixPicks(genres = listOf("rock"), years = 1980..1989)) { handed += it.songs }

        assertEquals(listOf("Livin' on a Prayer" to 1986), handed.map { it.title to it.year })
        coVerify(exactly = 2) { mb.searchRecordings(match { it.startsWith("((recording:") }, any()) }
    }
}
