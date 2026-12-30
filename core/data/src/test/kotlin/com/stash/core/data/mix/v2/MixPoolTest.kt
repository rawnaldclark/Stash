package com.stash.core.data.mix.v2

import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmSimilarTrack
import com.stash.core.data.lastfm.LastFmTag
import com.stash.core.data.lastfm.LastFmTopArtist
import com.stash.core.data.lastfm.LastFmTopTrack
import com.stash.core.data.library.RenamedSongs
import com.stash.core.data.musicbrainz.MusicBrainzClient
import com.stash.core.data.recs.ArtistKey
import com.stash.core.data.recs.OneSong
import com.stash.core.data.recs.SongKey
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    /** MusicBrainz with these recordings: it answers with the ones a question names, from the years it names. */
    private fun musicBrainzHas(vararg all: Triple<String, String, String>) {
        coEvery { mb.searchRecordings(any(), any()) } answers {
            val q = firstArg<String>()
            val years = Regex("""\[(\d+) TO (\d+)""").find(q)?.destructured?.let { (from, to) -> from.toInt()..to.toInt() } ?: 0..9999
            val asked = all.filter { (artist, title, date) ->
                date.take(4).toInt() in years && (q.startsWith("tag:") || if ("recording:" in q) "\"$title\"" in q else artist in q)
            }
            recordings(*asked.toTypedArray())
        }
    }

    /** What is read of songs, in order, each a little while: an answer that takes none is one the phone had. */
    private fun reading(clock: () -> Unit = {}, says: (String) -> List<LastFmTag>): List<String> {
        val read = ArrayList<String>()
        coEvery { lastFm.getTrackTopTags(any(), any()) } coAnswers { clock(); read += "${firstArg<String>()} - ${secondArg<String>()}"; Result.success(says(firstArg())) }
        return read
    }

    private val shoegaze = tags("shoegaze" to 1f, "a" to 0.5f, "b" to 0.4f)
    private val pop = tags("pop" to 1f, "a" to 0.5f, "b" to 0.4f)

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
        // In the 1990s by the artist's recordings: Infected (1994) and a 1995 live recording of Suffer. That song itself first came
        // out in 1988: the live recording does not make it a 1990s song.
        musicBrainzHas(
            Triple("Bad Religion", "Infected", "1994-08-30"), Triple("Bad Religion", "Suffer", "1995-01-01"), Triple("Bad Religion", "Suffer", "1988-09-08"),
        )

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

    @Test
    fun `while somebody waits the finds are handed over as they come, and the rest at the end`() = runTest {
        nothingElse()
        coEvery { lastFm.getTagTopTracks("shoegaze", any()) } returns Result.success((1..80).map { song("Artist $it", "Song $it") })
        reading { shoegaze }
        val handed = ArrayList<MixPool.Song>()

        val built = pool.build(MixPicks(genres = listOf("shoegaze")), want = 40, soon = 12) { handed += it.songs }

        assertEquals(12, handed.size)
        assertTrue(built.fitting >= 40)
        assertTrue(built.songs.containsAll(handed))
        MixPool(lastFm, mb).build(MixPicks(genres = listOf("shoegaze")), want = 40) { throw AssertionError("nobody waits") }
    }

    @Test
    fun `an artist on both genres' lists is read before those on one`() = runTest {
        nothingElse()
        coEvery { lastFm.getTagTopTracks("shoegaze", any()) } returns Result.success((1..30).map { song("S$it", "x") } + song("Both", "One"))
        coEvery { lastFm.getTagTopTracks("dream pop", any()) } returns Result.success((1..30).map { song("D$it", "x") } + song("Both", "Two"))
        val read = reading { if (it == "Both") tags("shoegaze" to 1f, "dream pop" to 0.8f, "b" to 0.4f) else shoegaze }

        val built = pool.build(MixPicks(genres = listOf("shoegaze", "dream pop")))

        assertEquals(setOf("Both - One", "Both - Two"), read.take(2).toSet())
        assertEquals(2, built.fitting)
    }

    @Test
    fun `an artist with a song that fits is asked for more, up to the few a mix takes, and one without is left alone`() = runTest {
        nothingElse()
        coEvery { lastFm.getTagTopTracks("shoegaze", any()) } returns Result.success(listOf(song("Ride", "Vapour Trail"), song("Pop Star", "Hit")))
        coEvery { lastFm.getArtistTopTracks("Ride", any()) } returns Result.success((1..10).map { song("Ride", "Song $it") })
        reading { if (it == "Ride") shoegaze else pop }

        val built = pool.build(MixPicks(genres = listOf("shoegaze")))

        assertEquals(List(MixPool.PER_ACT) { "Ride" }, built.songs.map { it.artist })
        coVerify(exactly = 1) { lastFm.getArtistTopTracks("Ride", any()) }
        coVerify(exactly = 0) { lastFm.getArtistTopTracks("Pop Star", any()) }
    }

    @Test
    fun `below a song nobody tagged, an artist's lesser played ones aren't asked about`() = runTest {
        nothingElse()
        coEvery { lastFm.getTagTopArtists("shoegaze", any()) } returns Result.success(listOf(LastFmTopArtist("Quiet Band", 0)))
        coEvery { lastFm.getArtistTopTags("Quiet Band") } returns Result.success(shoegaze)
        coEvery { lastFm.getArtistTopTracks("Quiet Band", any()) } returns
            Result.success((1..12).map { LastFmTopTrack("Quiet Band", "Song $it", 40_000 / it) })
        val read = reading { emptyList() }

        val built = pool.build(MixPicks(genres = listOf("shoegaze")))

        assertEquals(0, built.fitting)
        assertEquals(listOf("Quiet Band - Song 1", "Quiet Band - Song 2"), read)
    }

    @Test
    fun `a listed song hardly anyone tagged gets in once its artist's own list says it is well played`() = runTest {
        nothingElse()
        coEvery { lastFm.getTagTopTracks("shoegaze", any()) } returns Result.success(listOf(song("Ride", "Taste"), song("Ride", "Demo")))
        coEvery { lastFm.getTagTopArtists("shoegaze", any()) } returns Result.success(listOf(LastFmTopArtist("Ride", 0)))
        coEvery { lastFm.getArtistTopTags("Ride") } returns Result.success(shoegaze)
        coEvery { lastFm.getArtistTopTracks("Ride", any()) } returns
            Result.success(listOf(LastFmTopTrack("Ride", "Taste", 900_000), LastFmTopTrack("Ride", "Demo", 300)))
        reading { tags("shoegaze" to 1f) }

        val built = pool.build(MixPicks(genres = listOf("shoegaze")))

        assertEquals(listOf("Taste"), built.songs.map { it.title })
        assertFalse(built.songs.single().own)
    }

    @Test
    fun `an artist whose listed songs are from other years is still asked for the ones from these`() = runTest {
        nothingElse()
        musicBrainzHas(Triple("Elton John", "Your Song", "1970-04-10"), Triple("Elton John", "Tiny Dancer", "1971-11-05"), Triple("Elton John", "I'm Still Standing", "1983-07-01"))
        coEvery { lastFm.getTagTopTracks("rock", any()) } returns Result.success(listOf(song("Elton John", "Your Song"), song("Elton John", "Tiny Dancer")))
        coEvery { lastFm.getArtistTopTags("Elton John") } returns Result.success(tags("rock" to 1f, "piano" to 0.5f, "singer" to 0.4f))
        coEvery { lastFm.getArtistTopTracks("Elton John", any()) } returns
            Result.success(listOf(song("Elton John", "Your Song"), song("Elton John", "Tiny Dancer"), song("Elton John", "I'm Still Standing")))
        reading { tags("rock" to 1f, "piano" to 0.5f, "singer" to 0.4f) }

        val built = pool.build(MixPicks(genres = listOf("rock"), years = 1980..1989))

        assertEquals(listOf("I'm Still Standing" to 1983), built.songs.map { it.title to it.year })
    }

    @Test
    fun `a search asks Last fm no more than it may`() = runTest {
        nothingElse()
        var clock = 0L
        pool.now = { clock }
        coEvery { lastFm.getTagTopTracks("shoegaze", any()) } returns Result.success((1..300).map { song("Artist $it", "Song $it") })
        val read = reading({ clock += 100 }) { if (it.endsWith("1") || it.endsWith("2")) shoegaze else pop }

        val built = pool.build(MixPicks(genres = listOf("shoegaze")), want = 200, most = 30)

        assertTrue("${read.size} reads", read.size in 30..30 + MixPool.CHUNK)
        assertTrue(built.answered)
    }

    @Test
    fun `what the mix had is no find, and its artists are asked for more`() = runTest {
        nothingElse()
        coEvery { lastFm.getTagTopTracks("shoegaze", any()) } returns Result.success(listOf(song("Slowdive", "Alison"), song("Ride", "Vapour Trail")))
        coEvery { lastFm.getArtistTopTracks("Slowdive", any()) } returns Result.success(listOf(song("Slowdive", "Alison"), song("Slowdive", "Sugar for the Pill")))
        val read = reading { shoegaze }
        val known = setOf(SongKey.of("Slowdive", "Alison"))

        val built = pool.build(MixPicks(genres = listOf("shoegaze")), known = known, had = setOf(ArtistKey.of("Slowdive")))
        val first = ArrayList<String>()
        pool.firstFew(MixPicks(genres = listOf("shoegaze")), known = known) { few -> first += few.songs.map { it.title } }

        assertEquals(setOf("Sugar for the Pill", "Vapour Trail"), built.songs.map { it.title }.toSet())
        assertEquals(listOf("Vapour Trail"), first)
        assertTrue("Slowdive - Alison" !in read)
    }

    /** On a phone, a House mix held Stardust's song and its radio edit. */
    @Test
    fun `a song and its radio edit are one find, and its remix another`() = runTest {
        nothingElse()
        val song = "Music Sounds Better With You"
        coEvery { lastFm.getTagTopTracks("house", any()) } returns Result.success(
            listOf(song("Stardust", song), song("Stardust", "$song - Radio Edit"), song("Stardust", "$song (Bob Sinclar Remix)"), song("Modjo", "Lady - Radio Edit"), song("Modjo", "Lady")),
        )
        val read = reading { tags("house" to 1f, "a" to 0.5f, "b" to 0.4f) }
        val want = setOf(song, "$song (Bob Sinclar Remix)", "Lady - Radio Edit")

        val first = ArrayList<String>()
        pool.firstFew(MixPicks(genres = listOf("house"))) { few -> first += few.songs.map { it.title } }
        val built = pool.build(MixPicks(genres = listOf("house")))

        assertEquals(3, first.size)
        assertEquals(want, first.toSet())
        assertEquals(3, built.fitting)
        assertEquals(want, built.songs.map { it.title }.toSet())
        assertTrue("Stardust - $song - Radio Edit" !in read)
    }

    @Test
    fun `another version of a song the listener has is no find`() = runTest {
        nothingElse()
        coEvery { lastFm.getTagTopTracks("house", any()) } returns
            Result.success(listOf(song("Stardust", "Music Sounds Better With You"), song("Modjo", "Lady - Radio Edit"), song("Daft Punk", "Around the World")))
        reading { tags("house" to 1f, "a" to 0.5f, "b" to 0.4f) }
        val library = listOf(SongKey.of("Stardust, Alan Braxe", "Music Sounds Better with You - 2018 Remaster"), SongKey.of("Modjo", "Lady (Hear Me Tonight)"))

        val built = pool.build(MixPicks(genres = listOf("house")), known = (library + library.flatMap { OneSong.keysOfStored(it) }).toSet())

        assertEquals(listOf("Around the World"), built.songs.map { it.title })
    }

    @Test
    fun `two genres' finds hold a song once too`() = runTest {
        nothingElse()
        coEvery { lastFm.getTagTopTracks("house", any()) } returns Result.success(listOf(song("Stardust", "Music Sounds Better With You")))
        coEvery { lastFm.getTagTopTracks("disco", any()) } returns Result.success(listOf(song("Stardust", "Music Sounds Better With You - Radio Edit"), song("Chic", "Le Freak")))
        reading { tags("house" to 1f, "disco" to 0.9f, "b" to 0.4f) }

        val built = pool.build(MixPicks(genres = listOf("house", "disco"), blend = true))

        assertEquals(setOf("Music Sounds Better With You", "Le Freak"), built.songs.map { it.title }.toSet())
    }

    /** MusicBrainz is asked by the song's name: it would give a new remix the old song's year. */
    @Test
    fun `a mix of years takes no remix beside its song`() = runTest {
        nothingElse()
        coEvery { lastFm.getTagTopTracks("house", any()) } returns
            Result.success(listOf(song("Stardust", "Music Sounds Better With You"), song("Stardust", "Music Sounds Better With You (Someone's 2019 Remix)")))
        reading { tags("house" to 1f, "90s" to 0.5f, "b" to 0.4f) }
        musicBrainzHas(Triple("Stardust", "Music Sounds Better With You", "1998-07-20"))

        val built = pool.build(MixPicks(genres = listOf("house"), years = 1990..1999))

        assertTrue(built.songs.none { "Remix" in it.title })
        assertTrue(built.fitting <= 1)
    }

    @Test
    fun `when Last fm doesn't answer the search gives up, and says it did`() = runTest {
        nothingElse()
        coEvery { lastFm.getTagTopTracks("shoegaze", any()) } returns Result.success((1..100).map { song("Artist $it", "Song $it") })
        coEvery { lastFm.getTrackTopTags(any(), any()) } returns Result.failure(java.io.IOException("offline"))

        val built = pool.build(MixPicks(genres = listOf("shoegaze")))

        assertEquals(0, built.fitting)
        assertFalse(built.answered)
        coVerify(atMost = 2 * MixPool.SILENT) { lastFm.getTrackTopTags(any(), any()) }
    }

    @Test
    fun `a years mix asks MusicBrainz about several songs at once`() = runTest {
        nothingElse()
        val songs = (1..8).map { Triple("Band $it", "Tune $it", if (it == 8) "1977-01-01" else "198$it-01-01") }
        musicBrainzHas(*songs.toTypedArray(), Triple("Band 8", "Live", "1985-01-01"), Triple("Band 8", "Tune 8", "1985-01-01"))
        coEvery { lastFm.getTagTopTracks("rock", any()) } returns Result.success(songs.map { song(it.first, it.second) })
        reading { tags("rock" to 1f, "80s" to 0.6f, "classic rock" to 0.4f) }

        val built = pool.build(MixPicks(genres = listOf("rock"), years = 1980..1989))

        assertEquals((1..7).map { "Tune $it" to 1980 + it }.toSet(), built.songs.map { it.title to it.year }.toSet())
        coVerify(exactly = 2) { mb.searchRecordings(match { it.startsWith("((recording:") }, any()) }
    }

    @Test
    fun `with enough songs of the genre the mood's own artists in it are still looked for`() = runTest {
        nothingElse()
        coEvery { lastFm.getTagTopTracks("house", any()) } returns Result.success((1..60).map { song("Artist $it", "Song $it") })
        coEvery { lastFm.getTagTopArtists("house", any()) } returns Result.success(listOf(LastFmTopArtist("Calm", 0), LastFmTopArtist("Loud", 0)))
        coEvery { lastFm.getTagTopArtists("chill", any()) } returns Result.success(listOf(LastFmTopArtist("Calm", 0)))
        coEvery { lastFm.getArtistTopTracks("Calm", any()) } returns Result.success(listOf(song("Calm", "Slow Sunday")))
        reading { if (it == "Calm") tags("house" to 1f, "chill" to 0.8f, "b" to 0.4f) else tags("house" to 1f, "a" to 0.5f, "b" to 0.4f) }

        val built = pool.build(MixPicks(genres = listOf("house"), moods = listOf("chill")), want = 12)

        assertEquals("Slow Sunday", built.songs.first().title)
        assertEquals(1, built.withMood)
        coVerify(exactly = 0) { lastFm.getArtistTopTracks("Loud", any()) }
    }
}
