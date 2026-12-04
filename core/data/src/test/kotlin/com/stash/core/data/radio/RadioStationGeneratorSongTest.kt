package com.stash.core.data.radio

import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmSimilarArtist
import com.stash.core.data.lastfm.LastFmSimilarTrack
import com.stash.core.data.lastfm.LastFmTopTrack
import com.stash.data.ytmusic.CanonicalMatch
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.model.ArtistProfile
import com.stash.data.ytmusic.model.ArtistSummary
import com.stash.data.ytmusic.model.TrackSummary
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioStationGeneratorSongTest {
    private val lastFm: LastFmApiClient = mockk()
    private val yt: YTMusicApiClient = mockk()
    private fun gen() = RadioStationGenerator(lastFm, yt)

    @Test fun `song seed blends seed-artist tracks with similar tracks, resolves via search`() = runTest {
        coEvery { lastFm.getSimilarTracks("Lil Wayne", "A Milli", any()) } returns
            Result.success(listOf(
                LastFmSimilarTrack("Drake", "Forever", 0.9f),
                LastFmSimilarTrack("T.I.", "Whatever You Like", 0.7f)))
        coEvery { lastFm.getArtistTopTracks("Lil Wayne", any()) } returns
            Result.success(listOf(
                LastFmTopTrack("Lil Wayne", "6 Foot 7 Foot", 100),
                LastFmTopTrack("Lil Wayne", "Lollipop", 90)))
        // Song-radio candidates carry no Last.fm artwork and resolve via YT Music
        // search — which also yields the song's square album cover. Most resolve
        // WITH a cover; "T.I." resolves without one to exercise the video-frame
        // fallback so blank covers never reach Now Playing/queue/notif.
        coEvery { yt.searchCanonicalMatch(any(), any()) } answers {
            val artist = firstArg<String>()
            com.stash.data.ytmusic.CanonicalMatch(
                // A distinct id per song, in the 11-character shape real ids have:
                // only those are built into a thumbnail URL.
                videoId = "v%010d".format("$artist|${secondArg<String>()}".hashCode().toLong() and 0x7fffffffL),
                thumbnailUrl = if (artist == "T.I.") null
                    else "https://lh3.googleusercontent.com/cover=w1024-h1024",
            )
        }

        // Two similar songs are few: YouTube's related songs are asked for, and here it has none.
        coEvery { yt.getRelatedSongs(any()) } returns emptyList()

        val (session, batch) = gen().start(RadioSeed.Song("A Milli", "Lil Wayne"))

        assertTrue(batch.isNotEmpty())
        assertTrue(batch.all { it.youtubeId != null })
        assertTrue("has seed share", batch.any { it.artist == "Lil Wayne" })
        assertTrue("has similar tracks", batch.any { it.artist != "Lil Wayne" })
        assertTrue(session.played.isNotEmpty())
        // Every emitted track has album art, and the resolved square cover is used
        // when the search returned one (crisp, no black bars) rather than the
        // low-res video frame.
        assertTrue("all tracks have album art", batch.all { !it.albumArtUrl.isNullOrBlank() })
        assertTrue("resolved cover used", batch.any { it.albumArtUrl!!.contains("lh3.googleusercontent.com") })
    }

    /**
     * Every song-radio candidate but the seed needs a YouTube search, and the
     * first batch used to run them one after another: about a dozen searches,
     * 5-10 s before anything could play.
     */
    @Test fun `the first batch resolves its candidates concurrently`() = runTest {
        coEvery { lastFm.getSimilarTracks(any(), any(), any()) } returns
            Result.success((1..20).map { LastFmSimilarTrack("Artist $it", "Song $it", 0.5f) })
        coEvery { lastFm.getArtistTopTracks(any(), any()) } returns Result.success(emptyList())
        coEvery { yt.searchCanonicalMatch(any(), any()) } coAnswers {
            kotlinx.coroutines.delay(500) // one search's latency
            com.stash.data.ytmusic.CanonicalMatch(
                videoId = "v%010d".format("${firstArg<String>()}|${secondArg<String>()}".hashCode().toLong() and 0x7fffffffL),
                thumbnailUrl = null,
            )
        }

        val (_, batch) = gen().start(RadioSeed.Song("Seed", "Seed Artist", ytVideoId = "vSeed000001"))

        assertEquals(RadioStationGenerator.FIRST_BATCH, batch.size)
        // 11 searches back to back would take 5.5 s; in parallel a few rounds do.
        assertTrue("took ${testScheduler.currentTime} ms", testScheduler.currentTime <= 2_000)
    }

    private fun related(n: Int) = (1..n).map {
        TrackSummary("r%010d".format(it), "Related $it", "Related Artist $it", null, 200.0, "https://lh3.googleusercontent.com/r$it")
    }

    private fun resolveEverySearch() {
        coEvery { yt.searchCanonicalMatch(any(), any()) } answers {
            CanonicalMatch(videoId = "v%010d".format("${firstArg<String>()}|${secondArg<String>()}".hashCode().toLong() and 0x7fffffffL), thumbnailUrl = null)
        }
    }

    /**
     * #959: autoplay after "Tu Mil Jaaye" (Pixel 5, 12-03) asked Last.fm about "Arijit Singh, Madhubanti Bagchi,
     * Sachin-Jigar, Kumaar", found nothing past the seed, and the music stopped. Last.fm knows the lead act; it still
     * has no similar songs for this one, and YouTube Music's related songs make the station.
     */
    @Test fun `a credit of several acts asks Last fm for the lead act, and YouTube's related songs fill in`() = runTest {
        coEvery { lastFm.getSimilarTracks("Arijit Singh", "Tu Mil Jaaye", any()) } returns Result.success(emptyList())
        coEvery { lastFm.getArtistTopTracks("Arijit Singh", any()) } returns Result.success(listOf(
            LastFmTopTrack("Arijit Singh", "Tu Mil Jaaye", 100),
            LastFmTopTrack("Arijit Singh", "Tum Hi Ho", 90),
            LastFmTopTrack("Arijit Singh", "Channa Mereya", 80)))
        resolveEverySearch()
        // YouTube relates his own songs too: his share comes from his top songs, so these stay out.
        coEvery { yt.getRelatedSongs("BPZkZpGMpXA") } returns
            listOf(TrackSummary("a0000000001", "Zaalima", "Arijit Singh, Harshdeep Kaur", null, 200.0, null)) + related(15)

        val (_, batch) = gen().start(RadioSeed.Song("Tu Mil Jaaye", "Arijit Singh, Madhubanti Bagchi, Sachin-Jigar, Kumaar", "BPZkZpGMpXA"))

        assertEquals(RadioStationGenerator.FIRST_BATCH, batch.size)
        assertTrue("the lead act's songs", batch.any { it.title == "Tum Hi Ho" && it.artist == "Arijit Singh" })
        assertTrue("YouTube's related songs, with their own ids", batch.any { it.youtubeId == "r0000000001" })
        assertTrue("other acts make most of it", batch.count { it.artist.startsWith("Related Artist") } >= batch.size / 2)
        assertTrue("his songs among the related ones stay out", batch.none { it.title == "Zaalima" })
        coVerify(exactly = 0) { lastFm.getSimilarTracks(match { it.contains(",") }, any(), any()) }
        coVerify(exactly = 0) { lastFm.getArtistTopTracks(match { it.contains(",") }, any()) }
    }

    @Test fun `a seed without a videoId finds one to ask YouTube for its related songs`() = runTest {
        coEvery { lastFm.getSimilarTracks(any(), any(), any()) } returns Result.success(emptyList())
        coEvery { lastFm.getArtistTopTracks(any(), any()) } returns Result.success(emptyList())
        coEvery { yt.searchCanonicalMatch("Kumaar", "Song") } returns CanonicalMatch(videoId = "s0000000001", thumbnailUrl = null)
        coEvery { yt.getRelatedSongs("s0000000001") } returns related(15)

        val (_, batch) = gen().start(RadioSeed.Song("Song", "Kumaar"))

        assertTrue(batch.count { it.artist.startsWith("Related Artist") } >= RadioStationGenerator.FIRST_BATCH - 1)
    }

    @Test fun `with enough similar songs on Last fm YouTube's related songs stay out`() = runTest {
        coEvery { lastFm.getSimilarTracks(any(), any(), any()) } returns
            Result.success((1..RadioStationGenerator.SONG_SIMILAR_MIN).map { LastFmSimilarTrack("Artist $it", "Song $it", 0.5f) })
        coEvery { lastFm.getArtistTopTracks(any(), any()) } returns Result.success(emptyList())
        resolveEverySearch()

        gen().start(RadioSeed.Song("Seed", "Seed Artist", ytVideoId = "vSeed000001"))

        coVerify(exactly = 0) { yt.getRelatedSongs(any()) }
    }

    @Test fun `YouTube failing leaves the station Last fm found`() = runTest {
        coEvery { lastFm.getSimilarTracks(any(), any(), any()) } returns
            Result.success(listOf(LastFmSimilarTrack("Drake", "Forever", 0.9f)))
        coEvery { lastFm.getArtistTopTracks(any(), any()) } returns
            Result.success(listOf(LastFmTopTrack("Lil Wayne", "Lollipop", 90)))
        resolveEverySearch()
        coEvery { yt.getRelatedSongs(any()) } throws java.io.IOException("offline")

        val (_, batch) = gen().start(RadioSeed.Song("A Milli", "Lil Wayne", ytVideoId = "vSeed000001"))

        assertEquals(listOf("A Milli", "Lollipop", "Forever").sorted(), batch.map { it.title }.sorted())
    }

    /** The station grows from the seed's similar acts: those of the lead act, as Last.fm knows no credit. */
    @Test fun `a song station grows from the lead act's similar artists`() = runTest {
        coEvery { lastFm.getSimilarTracks(any(), any(), any()) } returns Result.success(emptyList())
        coEvery { lastFm.getArtistTopTracks(any(), any()) } returns Result.success(emptyList())
        coEvery { yt.getRelatedSongs(any()) } returns null
        coEvery { lastFm.getSimilarArtists("Arijit Singh", any()) } returns
            Result.success(listOf(LastFmSimilarArtist("Pritam", 0.9f)))
        coEvery { yt.resolveArtist("Pritam") } returns ArtistSummary("PRITAM_ID", "Pritam", null)
        coEvery { yt.getArtist("PRITAM_ID") } returns ArtistProfile("PRITAM_ID", "Pritam", null, null,
            (1..6).map { TrackSummary("p%010d".format(it), "Pritam song $it", "Pritam", null, 180.0, null) },
            emptyList(), emptyList(), emptyList())
        val generator = gen()

        val (session, first) = generator.start(RadioSeed.Song("Tu Mil Jaaye", "Arijit Singh, Kumaar", "BPZkZpGMpXA"))
        val next = generator.nextBatch(session)

        assertEquals(listOf("Tu Mil Jaaye"), first.map { it.title })
        assertEquals(6, next.count { it.artist == "Pritam" })
    }
}
