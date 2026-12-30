package com.stash.core.media.streaming

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.data.db.entity.TrackEntity
import com.stash.data.download.preview.PreviewUrlExtractor
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.YouTubeSearchGate
import com.stash.data.ytmusic.model.SearchAllResults
import com.stash.data.ytmusic.model.SearchResultSection
import com.stash.data.ytmusic.model.TopResultItem
import com.stash.data.ytmusic.model.TrackSummary
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class YouTubeStreamResolverTest {

    /**
     * Regression: structural-concurrency bug — `runCatching` inside
     * `resolve()` used to catch `CancellationException` (a Throwable)
     * and convert it to a null result, which then surfaces upstream as
     * `StreamRoutingResult.NotAvailable` → "Couldn't find this track"
     * snackbar — even when the resolve was simply preempted by a newer
     * tap. The fix rethrows CE inside the `runCatching.onFailure`.
     */
    @Test
    fun resolve_propagatesCancellationException_notSwallowAsNull() = runTest {
        val extractor: PreviewUrlExtractor = mockk()
        val ytMusic: YTMusicApiClient = mockk()
        // Mock throws CE synchronously — simulates an in-flight
        // extraction call hitting a suspension point that observes
        // parent cancellation. resolve() defaults allowYtDlp=true, which
        // routes through the raced extractStreamUrl path.
        coEvery { extractor.extractStreamUrl(any(), any()) } throws
            CancellationException("outer cancel")
        val resolver = YouTubeStreamResolver(extractor, ytMusic, policy())
        val track = trackWithYoutubeId("abc123def45")

        try {
            resolver.resolve(track)
            fail("Expected CancellationException to propagate")
        } catch (expected: CancellationException) {
            // pass — cancellation reached us, not converted to null
        }
    }

    /**
     * Same regression as above, but for the metadata-search path that
     * runs when the track has no stored `youtubeId`.
     */
    @Test
    fun searchYouTubeForVideoId_propagatesCancellationException() = runTest {
        val extractor: PreviewUrlExtractor = mockk()
        val ytMusic: YTMusicApiClient = mockk()
        coEvery { ytMusic.searchAll(any()) } throws
            CancellationException("outer cancel")
        val resolver = YouTubeStreamResolver(extractor, ytMusic, policy())
        // Track without youtubeId — forces the search path.
        val track = trackWithoutYoutubeId(artist = "X", title = "Y")

        try {
            resolver.resolve(track)
            fail("Expected CancellationException to propagate")
        } catch (expected: CancellationException) {
            // pass
        }
    }

    /**
     * Regression lock for the existing timeout behaviour: a genuine
     * extraction stall past `YT_RESOLVE_TIMEOUT_MS` (35s) still
     * surfaces as null (and upstream as `NotAvailable`), separate
     * from a cancellation. Catches the case where the CE-rethrow
     * fix accidentally turns `withTimeoutOrNull` into `withTimeout`.
     * `runTest`'s virtual time skips the real 35-60s wait.
     */
    @Test
    fun resolve_returnsNull_onGenuineExtractionTimeout() = runTest {
        val extractor: PreviewUrlExtractor = mockk()
        val ytMusic: YTMusicApiClient = mockk()
        coEvery { extractor.extractStreamUrlViaYtDlp(any()) } coAnswers {
            delay(60_000)
            "unreachable"
        }
        val resolver = YouTubeStreamResolver(extractor, ytMusic, policy())
        val track = trackWithYoutubeId("abc123def45")

        val result = resolver.resolve(track)
        assertThat(result).isNull()
    }

    /**
     * Playback resolution (allowYtDlp=true) races both lanes rather than going
     * straight to yt-dlp.
     *
     * This test previously pinned the opposite, as "the core of the 2026-06-08
     * fix": the InnerTube URLs of that day were PO-token-gated, 403'd past ~1MB
     * and could not stream a full track, so playback was pinned to yt-dlp direct.
     * That pinning outlived its cause — yt-dlp now extracts by pinning
     * `player_client=android_vr`, a client InnerTubeClient can query itself, so
     * the slow lane was spawning Python to make one HTTPS request. Racing is safe
     * again because AudioUrlTailProbe rejects a URL that can't serve its final
     * byte, so a gated URL falls through to yt-dlp instead of reaching ExoPlayer.
     */
    @Test
    fun resolve_allowYtDlpTrue_racesBothLanes_notYtDlpDirect() = runTest {
        val extractor: PreviewUrlExtractor = mockk()
        val ytMusic: YTMusicApiClient = mockk()
        coEvery { extractor.extractStreamUrl("abc123def45", true, false) } returns "https://raced/abc123def45"
        every { extractor.observedCodec("abc123def45") } returns "opus"
        every { extractor.statedLevel(any()) } returns null
        val resolver = YouTubeStreamResolver(extractor, ytMusic, policy())

        val result = resolver.resolve(trackWithYoutubeId("abc123def45"), allowYtDlp = true)

        assertThat(result?.url).isEqualTo("https://raced/abc123def45")
        assertThat(result?.codec).isEqualTo("opus")
        coVerify(exactly = 1) { extractor.extractStreamUrl("abc123def45", true, false) }
        coVerify(exactly = 0) { extractor.extractStreamUrlViaYtDlp(any()) }
    }

    /**
     * Background queue-fill (allowYtDlp=false) keeps using the cheap
     * InnerTube fast lane to seed the deep in-order timeline — these
     * placeholder URLs never actually stream audio (prefetch / 403-refresh
     * swap them to yt-dlp before playback).
     */
    @Test
    fun resolve_allowYtDlpFalse_routesToInnerTubeFastLaneOnly() = runTest {
        val extractor: PreviewUrlExtractor = mockk()
        val ytMusic: YTMusicApiClient = mockk()
        coEvery { extractor.extractStreamUrl("abc123def45", false, false) } returns "https://innertube/abc123def45"
        // Deliberately NOT "opus": the resolver used to hardcode a codec, so a
        // test that only ever expects the default would pass against the bug it
        // is meant to catch. Asserting a non-default value proves the observed
        // codec is actually threaded through.
        every { extractor.observedCodec("abc123def45") } returns "aac"
        every { extractor.statedLevel(any()) } returns null
        val resolver = YouTubeStreamResolver(extractor, ytMusic, policy())

        val result = resolver.resolve(trackWithYoutubeId("abc123def45"), allowYtDlp = false)

        assertThat(result?.url).isEqualTo("https://innertube/abc123def45")
        assertThat(result?.codec).isEqualTo("aac")
        coVerify(exactly = 1) { extractor.extractStreamUrl("abc123def45", false, false) }
        coVerify(exactly = 0) { extractor.extractStreamUrlViaYtDlp(any()) }
    }

    /** How loud YouTube says the song is comes along, for loudness normalization; no answer says it, no level. */
    @Test
    fun resolve_bringsHowLoudYouTubeSaysTheSongIs() = runTest {
        val extractor: PreviewUrlExtractor = mockk()
        coEvery { extractor.extractStreamUrl("abc123def45", true, false) } returns "https://raced/abc123def45"
        every { extractor.observedCodec("abc123def45") } returns "opus"
        every { extractor.statedLevel("abc123def45") } returnsMany listOf(com.stash.core.model.StatedLevel(-8.7f), null)
        val resolver = YouTubeStreamResolver(extractor, mockk<YTMusicApiClient>(), policy())

        assertThat(resolver.resolve(trackWithYoutubeId("abc123def45"))?.level?.lufs).isEqualTo(-8.7f)
        assertThat(resolver.resolve(trackWithYoutubeId("abc123def45"))?.level).isNull()
    }

    /** Data saver on mobile data with Lossless off: the resolver asks the extractor for the lowest audio quality. */
    @Test
    fun resolve_lowestLossyQuality_asksForTheLowestQuality() = runTest {
        val extractor: PreviewUrlExtractor = mockk()
        val ytMusic: YTMusicApiClient = mockk()
        coEvery { extractor.extractStreamUrl("abc123def45", true, true) } returns "https://low/abc123def45"
        every { extractor.observedCodec("abc123def45") } returns "opus"
        every { extractor.statedLevel(any()) } returns null
        val resolver = YouTubeStreamResolver(extractor, ytMusic, policy(LossyQuality.LOWEST))

        val result = resolver.resolve(trackWithYoutubeId("abc123def45"), allowYtDlp = true)

        assertThat(result?.url).isEqualTo("https://low/abc123def45")
        coVerify(exactly = 1) { extractor.extractStreamUrl("abc123def45", true, true) }
    }

    /** Data saver on mobile data with Lossless on: YouTube's best stands in for FLAC, not its lowest. */
    @Test
    fun resolve_dataSaverWithLossless_asksForTheBestQuality() = runTest {
        val extractor: PreviewUrlExtractor = mockk()
        val ytMusic: YTMusicApiClient = mockk()
        coEvery { extractor.extractStreamUrl("abc123def45", true, false) } returns "https://best/abc123def45"
        every { extractor.observedCodec("abc123def45") } returns "opus"
        every { extractor.statedLevel(any()) } returns null
        val resolver = YouTubeStreamResolver(extractor, ytMusic, policy(LossyQuality.DATA_SAVER))

        assertThat(resolver.resolve(trackWithYoutubeId("abc123def45"), allowYtDlp = true)?.url)
            .isEqualTo("https://best/abc123def45")
        coVerify(exactly = 0) { extractor.extractStreamUrl(any(), any(), true) }
    }

    /**
     * A YouTube stream brings its video's thumbnail as the cover, the way the lossless resolvers bring
     * Qobuz's. It brought none, so a song only YouTube can play kept a blank row for good: nothing it
     * played ever filled the art (Garden by Death Plus, played 11 times, still blank; device 2026-09-26).
     */
    @Test
    fun resolve_bringsTheVideosThumbnailAsTheCover() = runTest {
        val extractor: PreviewUrlExtractor = mockk()
        val ytMusic: YTMusicApiClient = mockk()
        coEvery { ytMusic.searchCanonicalVideoId("Death Plus", "Garden") } returns "9Vz-MkbnSg4"
        coEvery { extractor.extractStreamUrl("9Vz-MkbnSg4", true, false) } returns "https://raced/9Vz-MkbnSg4"
        every { extractor.observedCodec("9Vz-MkbnSg4") } returns "opus"
        every { extractor.statedLevel(any()) } returns null
        val resolver = YouTubeStreamResolver(extractor, ytMusic, policy())

        val result = resolver.resolve(trackWithoutYoutubeId("Death Plus", "Garden"), allowYtDlp = true)

        assertThat(result?.coverArtUrl).isEqualTo("https://i.ytimg.com/vi/9Vz-MkbnSg4/maxresdefault.jpg")
    }

    /**
     * The extractor takes only ids with the YouTube video-id shape. A song whose stored id has
     * another shape still plays: the resolver finds its video by metadata, as for a song with none.
     */
    @Test
    fun resolve_storedIdWithoutTheVideoIdShape_findsTheVideoBySearch() = runTest {
        listOf("../x", "a%(title)s", "abc123", "").forEach { storedId ->
            val extractor: PreviewUrlExtractor = mockk()
            val ytMusic: YTMusicApiClient = mockk()
            coEvery { ytMusic.searchCanonicalVideoId("Death Plus", "Garden") } returns "9Vz-MkbnSg4"
            coEvery { extractor.extractStreamUrl("9Vz-MkbnSg4", true, false) } returns "https://raced/9Vz-MkbnSg4"
            every { extractor.observedCodec("9Vz-MkbnSg4") } returns "opus"
            every { extractor.statedLevel(any()) } returns null
            val resolver = YouTubeStreamResolver(extractor, ytMusic, policy())
            val track = trackWithoutYoutubeId("Death Plus", "Garden").copy(youtubeId = storedId)

            val result = resolver.resolve(track, allowYtDlp = true)

            assertThat(result?.url).isEqualTo("https://raced/9Vz-MkbnSg4")
            coVerify(exactly = 0) { extractor.extractStreamUrl(storedId, any(), any()) }
        }
    }

    /**
     * The search fallback's pick between a song's explicit and clean copies. Measured 2026-10-26: an
     * unfiltered search for "Kanye West Father Stretch My Hands Pt. 1" showed the explicit song only
     * as the top card and its clean twin as the Songs row, so "the first Songs row" played the clean
     * edit. The twin is taken by the track's advisory: the explicit one unless it's known clean.
     */
    @Test
    fun resolve_searchFallback_picksTheExplicitTwinUnlessTheTrackIsKnownClean() = runTest {
        val clean = TrackSummary(
            videoId = "_MIsk8VoNhM", title = "Father Stretch My Hands Pt. 1", artist = "Kanye West",
            album = null, durationSeconds = 0.0, thumbnailUrl = null,
        )
        val explicitCard = clean.copy(videoId = "wuO4_P_8p-Q", durationSeconds = 136.0, explicit = true)
        val results = SearchAllResults(
            listOf(
                SearchResultSection.Top(TopResultItem.TrackTop(explicitCard)),
                SearchResultSection.Songs(listOf(clean)),
            ),
        )
        val expected = mapOf(true to "wuO4_P_8p-Q", null to "wuO4_P_8p-Q", false to "_MIsk8VoNhM")
        for ((explicit, videoId) in expected) {
            val extractor: PreviewUrlExtractor = mockk()
            val ytMusic: YTMusicApiClient = mockk()
            coEvery { ytMusic.searchCanonicalVideoId(any(), any(), any()) } returns null
            coEvery { ytMusic.searchAll(any()) } returns results
            coEvery { extractor.extractStreamUrl(any(), true, false) } answers { "https://raced/${firstArg<String>()}" }
            every { extractor.observedCodec(any()) } returns "opus"
            every { extractor.statedLevel(any()) } returns null
            val resolver = YouTubeStreamResolver(extractor, ytMusic, policy())
            val track = trackWithoutYoutubeId("Kanye West", "Father Stretch My Hands Pt. 1").copy(explicit = explicit)

            val result = resolver.resolve(track, allowYtDlp = true)

            assertWithMessage("explicit=$explicit").that(result?.url).isEqualTo("https://raced/$videoId")
        }
    }

    @Test
    fun `while YouTube refuses searches a song without an id asks nothing, and one with an id plays`() = runTest {
        val extractor: PreviewUrlExtractor = mockk()
        val ytMusic: YTMusicApiClient = mockk()
        coEvery { extractor.extractStreamUrl("abc123def45", true, false) } returns "https://raced/abc123def45"
        every { extractor.observedCodec("abc123def45") } returns "opus"
        every { extractor.statedLevel(any()) } returns null
        val gate = YouTubeSearchGate().apply { note(403) }
        val resolver = YouTubeStreamResolver(extractor, ytMusic, policy(), gate)

        assertThat(resolver.resolve(trackWithoutYoutubeId("X", "Y"))).isNull()
        coVerify(exactly = 0) { ytMusic.searchCanonicalVideoId(any(), any(), any()) }
        coVerify(exactly = 0) { ytMusic.searchAll(any()) }

        assertThat(resolver.resolve(trackWithYoutubeId("abc123def45"))?.url).isEqualTo("https://raced/abc123def45")
    }

    @Test
    fun `a refused search is not followed by a second one, a search without a match is`() = runTest {
        val extractor: PreviewUrlExtractor = mockk()
        val gate = YouTubeSearchGate()
        val ytMusic: YTMusicApiClient = mockk()
        coEvery { ytMusic.searchAll(any()) } returns SearchAllResults(emptyList())
        coEvery { ytMusic.searchCanonicalVideoId(any(), any(), any()) } returns null
        val resolver = YouTubeStreamResolver(extractor, ytMusic, policy(), gate)
        assertThat(resolver.resolve(trackWithoutYoutubeId("X", "Y"))).isNull()
        coVerify(exactly = 1) { ytMusic.searchAll(any()) }

        coEvery { ytMusic.searchCanonicalVideoId(any(), any(), any()) } coAnswers { gate.note(403); null }
        assertThat(resolver.resolve(trackWithoutYoutubeId("X", "Y"))).isNull()
        coVerify(exactly = 2) { ytMusic.searchCanonicalVideoId(any(), any(), any()) }
        coVerify(exactly = 1) { ytMusic.searchAll(any()) }
    }

    private fun policy(quality: LossyQuality = LossyQuality.FULL): StreamQualityPolicy =
        mockk { coEvery { lossyQuality() } returns quality }

    private fun trackWithYoutubeId(id: String): TrackEntity = TrackEntity(
        id = 1L,
        title = "Title",
        artist = "Artist",
        album = "Album",
        durationMs = 200_000L,
        youtubeId = id,
    )

    private fun trackWithoutYoutubeId(artist: String, title: String): TrackEntity = TrackEntity(
        id = 2L,
        title = title,
        artist = artist,
        album = "Album",
        durationMs = 200_000L,
        youtubeId = null,
    )
}
