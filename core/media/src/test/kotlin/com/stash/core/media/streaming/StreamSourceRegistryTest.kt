package com.stash.core.media.streaming

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.library.SongEdits
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.media.diagnostics.PlaybackDiagnosticsLog
import com.stash.data.download.lossless.LosslessAvailability
import com.stash.data.download.lossless.LosslessQualityTier
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.lossless.qbdlx.QbdlxCredentialStore
import com.stash.data.download.lossless.quota.LosslessQuota
import com.stash.data.download.lossless.relay.LosslessConfigFetcher
import com.stash.data.download.lossless.relay.TidalRelay
import com.stash.data.ytmusic.YouTubeSearchGate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StreamSourceRegistryTest {

    private val qbdlx: QbdlxStreamResolver = mockk()
    private val jiosaavn: JioSaavnStreamResolver = mockk {
        coEvery { resolve(any()) } returns null
    }
    private val youtube: YouTubeStreamResolver = mockk()
    private val streamingPreference: StreamingPreference = mockk {
        // Default: no test toggle on. Individual tests override as needed.
        coEvery { isForceQbdlxOnly() } returns false
        coEvery { isSkipQobuz() } returns false
    }

    private val losslessPrefs: LosslessSourcePreferences = mockk {
        coEvery { enabledNow() } returns true // the Lossless switch, on by default
    }

    private val log = PlaybackDiagnosticsLog()

    private fun registry(dispatcher: CoroutineDispatcher = Dispatchers.IO, soundCloud: SoundCloudStreamResolver? = null) = StreamSourceRegistry(
        qbdlx, jiosaavn, youtube, streamingPreference,
        LosslessSourceHealth(), losslessPrefs, dispatcher, log, soundCloud = soundCloud,
    )

    @Test fun `SoundCloud miss never searches another service`() = runTest {
        val sc = mockk<SoundCloudStreamResolver> { coEvery { resolve(any()) } returns null }
        val track = stubTrack().copy(soundCloudId = "123")
        assertThat(registry(soundCloud = sc).resolve(track)).isNull()
        coVerify(exactly = 0) { youtube.resolve(any(), any()) }
        coVerify(exactly = 0) { qbdlx.resolve(any()) }
    }

    // ------------------------------------------------------------------------------------- YouTube's search refuses the phone

    private var nowNs = 0L

    private fun registryAsking(gate: YouTubeSearchGate) = StreamSourceRegistry(
        qbdlx, jiosaavn, youtube, streamingPreference,
        LosslessSourceHealth(), losslessPrefs, Dispatchers.IO, log, searchGate = gate, nanoTime = { nowNs },
    )

    /** Nothing has the song: Qobuz and JioSaavn miss, and YouTube can't look for it. */
    private fun nothingHasIt() {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { youtube.resolve(any(), any()) } returns null
    }

    @Test
    fun `a song nothing has while YouTube refuses searches is not asked for twice in a play`() = runTest {
        nothingHasIt()
        val registry = registryAsking(YouTubeSearchGate().apply { note(403) })
        val song = stubTrack().copy(youtubeId = null)

        assertThat(registry.searchRefusedFor(song.id)).isFalse()
        assertThat(registry.resolve(song)).isNull()
        assertThat(registry.searchRefusedFor(song.id)).isTrue()
        assertThat(registry.resolve(song)).isNull() // the player opens what it just looked up
        coVerify(exactly = 1) { qbdlx.resolve(any()) }

        // The next tap, a while later, asks every source again.
        nowNs += 10_000_000_000L
        assertThat(registry.searchRefusedFor(song.id)).isFalse()
        coEvery { qbdlx.resolve(any()) } returns stubStreamUrl("qbdlx")
        assertThat(registry.resolve(song)!!.origin).isEqualTo("qbdlx")
    }

    @Test
    fun `it is asked for again as soon as YouTube answers a search`() = runTest {
        nothingHasIt()
        val gate = YouTubeSearchGate().apply { note(429) }
        val registry = registryAsking(gate)
        val song = stubTrack().copy(youtubeId = null)
        assertThat(registry.resolve(song)).isNull()

        gate.note(200)
        coEvery { youtube.resolve(any(), any()) } returns stubStreamUrl("youtube")
        assertThat(registry.searchRefusedFor(song.id)).isFalse()
        assertThat(registry.resolve(song)!!.origin).isEqualTo("youtube")
    }

    @Test
    fun `any other miss is not put down to the search - it answers, the song has an id, or it was only a look-ahead`() = runTest {
        nothingHasIt()
        val answers = registryAsking(YouTubeSearchGate())
        val song = stubTrack().copy(youtubeId = null)
        assertThat(answers.resolve(song)).isNull()
        assertThat(answers.searchRefusedFor(song.id)).isFalse()

        val refuses = registryAsking(YouTubeSearchGate().apply { note(403) })
        val known = stubTrack().copy(youtubeId = "abc123def45")
        assertThat(refuses.resolve(known)).isNull()
        assertThat(refuses.searchRefusedFor(known.id)).isFalse()
        assertThat(refuses.resolve(song, speculative = true)).isNull()
        assertThat(refuses.searchRefusedFor(song.id)).isFalse()
    }

    private fun registryWithTidal(tidal: TidalStreamResolver) = StreamSourceRegistry(
        qbdlx, jiosaavn, youtube, streamingPreference,
        LosslessSourceHealth(), losslessPrefs, Dispatchers.IO, log, tidal,
    )

    private fun registryPreferringAac(tidal: TidalStreamResolver, prefer: Boolean) = StreamSourceRegistry(
        qbdlx, jiosaavn, youtube, streamingPreference,
        LosslessSourceHealth(), losslessPrefs, Dispatchers.IO, log, tidal, null,
        mockk<StreamQualityPolicy> {
            coEvery { preferTidalAac() } returns prefer
            coEvery { dataSaverApplies() } returns false
        },
    )

    /**
     * Pixel 5, 2026-12-28: "Paper Planes" renamed "Planes Test" by "Mia Test" (Edit details) played Tidal's FLAC until the app
     * was restarted, and YouTube's AAC from then on.
     */
    @Test fun `a renamed song is asked for by the names it came with, everywhere`() = runTest {
        val asked = mutableListOf<TrackEntity>()
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(capture(asked)) } returns null
        coEvery { jiosaavn.resolve(capture(asked)) } returns null
        coEvery { youtube.resolve(capture(asked), any()) } returns null
        val tidal: TidalStreamResolver = mockk {
            coEvery { resolve(capture(asked)) } returns null
            coEvery { cachedCatalog(capture(asked)) } returns null
        }
        val edits = mockk<SongEdits> {
            coEvery { asItCame(any<TrackEntity>()) } answers { firstArg<TrackEntity>().copy(title = "Paper Planes", artist = "M.I.A.") }
        }
        val registry = StreamSourceRegistry(
            qbdlx, jiosaavn, youtube, streamingPreference,
            LosslessSourceHealth(), losslessPrefs, StandardTestDispatcher(testScheduler), log, tidal, songEdits = edits,
        )
        val renamed = stubTrack().copy(title = "Planes Test", artist = "Mia Test")

        registry.resolve(renamed)
        registry.resolveYouTubeRefresh(renamed)
        registry.cachedCatalog(renamed)

        coVerify(exactly = 1) { qbdlx.resolve(any()) }
        coVerify(exactly = 1) { tidal.resolve(any()) }
        coVerify(exactly = 1) { tidal.cachedCatalog(any()) }
        assertThat(asked.map { it.title to it.artist }.distinct()).containsExactly("Paper Planes" to "M.I.A.")
        assertThat(asked.map { it.id }.distinct()).containsExactly(renamed.id)
    }

    private fun aacStream() = StreamUrl(
        url = "https://example.test/tidal.mp4", expiresAtMs = Long.MAX_VALUE, codec = "aac", bitrateKbps = 320, origin = "tidal",
    )

    @Test
    fun `prefer Tidal AAC on asks Tidal AAC before Qobuz`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns stubStreamUrl("qbdlx")
        coEvery { youtube.resolve(any(), any()) } returns null
        val tidal: TidalStreamResolver = mockk {
            coEvery { resolveAacOnly(any()) } returns aacStream()
            coEvery { resolve(any()) } returns stubStreamUrl("tidal")
        }

        val result = registryPreferringAac(tidal, prefer = true).resolve(stubTrack())

        assertThat(result!!.codec).isEqualTo("aac")
        assertThat(result.origin).isEqualTo("tidal")
        coVerify(exactly = 0) { qbdlx.resolve(any()) }
        coVerify(exactly = 0) { tidal.resolve(any()) }
    }

    @Test
    fun `prefer Tidal AAC falls straight through to Qobuz on a miss`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns stubStreamUrl("qbdlx")
        coEvery { youtube.resolve(any(), any()) } returns null
        // Busy, spent, 429 and errors all reach the registry as null from resolveAacOnly.
        val tidal: TidalStreamResolver = mockk {
            coEvery { resolveAacOnly(any()) } returns null
            coEvery { resolve(any()) } returns stubStreamUrl("tidal")
        }

        val result = registryPreferringAac(tidal, prefer = true).resolve(stubTrack())

        assertThat(result!!.origin).isEqualTo("qbdlx")
        coVerifyOrder {
            tidal.resolveAacOnly(any())
            qbdlx.resolve(any())
        }
    }

    @Test
    fun `prefer Tidal AAC that throws still reaches Qobuz`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns stubStreamUrl("qbdlx")
        coEvery { youtube.resolve(any(), any()) } returns null
        val tidal: TidalStreamResolver = mockk {
            coEvery { resolveAacOnly(any()) } throws IllegalStateException("boom")
        }

        assertThat(registryPreferringAac(tidal, prefer = true).resolve(stubTrack())!!.origin).isEqualTo("qbdlx")
    }

    @Test
    fun `prefer Tidal AAC off keeps the chain as it was`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { youtube.resolve(any(), any()) } returns null
        val tidal: TidalStreamResolver = mockk {
            coEvery { resolve(any()) } returns stubStreamUrl("tidal")
        }

        val result = registryPreferringAac(tidal, prefer = false).resolve(stubTrack())

        assertThat(result!!.origin).isEqualTo("tidal")
        assertThat(result.codec).isEqualTo("flac")
        coVerifyOrder {
            qbdlx.resolve(any())
            tidal.resolve(any())
        }
        coVerify(exactly = 0) { tidal.resolveAacOnly(any()) }
        coVerify(exactly = 0) { tidal.needsRelayAacOnly(any()) }
    }

    @Test
    fun `prefer Tidal AAC is skipped with the Lossless switch off`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { losslessPrefs.enabledNow() } returns false
        coEvery { youtube.resolve(any(), any()) } returns stubStreamUrl("youtube")
        val tidal: TidalStreamResolver = mockk()

        val result = registryPreferringAac(tidal, prefer = true).resolve(stubTrack())

        assertThat(result!!.origin).isEqualTo("youtube")
        coVerify(exactly = 0) { tidal.resolveAacOnly(any()) }
    }

    @Test
    fun `a speculative prefetch with prefer Tidal AAC on never asks the relay`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns stubStreamUrl("qbdlx")
        val tidal: TidalStreamResolver = mockk {
            coEvery { needsRelayAacOnly(any()) } returns true
            coEvery { needsRelay(any()) } returns false
        }

        val result = registryPreferringAac(tidal, prefer = true)
            .resolve(stubTrack(), allowYouTube = true, allowYtDlp = true, speculative = true)

        // No FLAC cached for a song the real play will stream as AAC.
        assertThat(result).isNull()
        coVerify(exactly = 0) { tidal.resolveAacOnly(any()) }
        coVerify(exactly = 0) { qbdlx.resolve(any()) }
    }

    @Test
    fun `speculative prefetch with prefer Tidal AAC on walks on past a cached AAC miss`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns stubStreamUrl("qbdlx")
        val tidal: TidalStreamResolver = mockk {
            coEvery { needsRelayAacOnly(any()) } returns false
            coEvery { resolveAacOnly(any()) } returns null
            coEvery { needsRelay(any()) } returns false
            coEvery { resolve(any()) } returns null
        }

        val result = registryPreferringAac(tidal, prefer = true)
            .resolve(stubTrack(), allowYouTube = true, allowYtDlp = true, speculative = true)

        assertThat(result!!.origin).isEqualTo("qbdlx")
    }

    @Test
    fun `speculative prefetch never asks the Tidal relay and caches no lossy stand-in`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { youtube.resolve(any(), any()) } returns stubStreamUrl("youtube")
        val tidal: TidalStreamResolver = mockk {
            coEvery { needsRelay(any()) } returns true
            coEvery { resolve(any()) } returns stubStreamUrl("tidal")
        }
        val track = stubTrack()

        val result = registryWithTidal(tidal).resolve(track, allowYouTube = true, allowYtDlp = true, speculative = true)

        assertThat(result).isNull()
        coVerify(exactly = 0) { tidal.resolve(any()) }
        coVerify(exactly = 0) { youtube.resolve(any(), any()) }
        coVerify(exactly = 0) { jiosaavn.resolve(any()) }
    }

    @Test
    fun `speculative prefetch walks on past a cached Tidal miss`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { youtube.resolve(any(), any()) } returns stubStreamUrl("youtube")
        val tidal: TidalStreamResolver = mockk {
            coEvery { needsRelay(any()) } returns false
            coEvery { resolve(any()) } returns null
        }

        val result = registryWithTidal(tidal).resolve(stubTrack(), allowYouTube = true, allowYtDlp = true, speculative = true)

        assertThat(result!!.origin).isEqualTo("youtube")
    }

    @Test
    fun `a real play asks Tidal`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { youtube.resolve(any(), any()) } returns null
        val tidal: TidalStreamResolver = mockk {
            coEvery { resolve(any()) } returns stubStreamUrl("tidal")
        }

        val result = registryWithTidal(tidal).resolve(stubTrack(), allowYouTube = true, allowYtDlp = true)

        assertThat(result!!.origin).isEqualTo("tidal")
        coVerify(exactly = 0) { tidal.needsRelay(any()) }
    }

    private fun stubStreamUrl(origin: String) = StreamUrl(
        url = "https://example.test/$origin.flac",
        expiresAtMs = Long.MAX_VALUE,
        codec = "flac",
        origin = origin,
    )

    /**
     * The background-fill path passes `allowYtDlp = false` so the YouTube
     * fallback resolves via the fast InnerTube engine only. Verify the flag
     * is forwarded to [YouTubeStreamResolver.resolve].
     */
    @Test
    fun resolve_passes_allowYtDlp_to_youtube_resolver() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { youtube.resolve(any(), any()) } returns null
        val track = stubTrack()

        registry().resolve(track, allowYouTube = true, allowYtDlp = false)

        coVerify { youtube.resolve(track, allowYtDlp = false) }
    }

    /**
     * Foreground (user-tap) callers leave `allowYtDlp` at its default of
     * `true`, so the slower yt-dlp path stays available.
     */
    @Test
    fun resolve_defaults_allowYtDlp_true() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { youtube.resolve(any(), any()) } returns null
        val track = stubTrack()

        registry().resolve(track, allowYouTube = true)

        coVerify { youtube.resolve(track, allowYtDlp = true) }
    }

    /**
     * The active lossless source (qbdlx) misses → the registry falls through
     * to youtube.
     */
    @Test
    fun resolve_falls_to_youtube_when_lossless_misses() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { youtube.resolve(any(), any()) } returns null
        val track = stubTrack()

        registry().resolve(track, allowYouTube = true)

        coVerify { qbdlx.resolve(track) }
        coVerify { youtube.resolve(track, allowYtDlp = true) }
    }

    /**
     * qbdlx is the PRIMARY lossless source, tried first: when qbdlx produces a
     * [StreamUrl], the registry returns it and never consults the YouTube
     * fallback.
     */
    @Test
    fun resolve_uses_qbdlx_before_youtube() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns stubStreamUrl("qbdlx")
        coEvery { youtube.resolve(any(), any()) } returns null
        val track = stubTrack()

        val result = registry().resolve(track, allowYouTube = true)

        assertThat(result?.origin).isEqualTo("qbdlx")
        coVerify { qbdlx.resolve(track) }
        // The hedged fast lane may have started alongside qbdlx; the yt-dlp-capable rung must not.
        coVerify(exactly = 0) { youtube.resolve(any(), allowYtDlp = true) }
    }

    /**
     * qbdlx (quota-capped) must NOT run on the speculative queue-wide
     * background fill (allowYtDlp = false); only on foreground/next-up resolves.
     * Otherwise the fill stalls on its latency and starves the fast YouTube
     * fallback, leaving the timeline too sparse to skip through or auto-advance.
     * The fast path (youtube) is what populates the timeline.
     */
    @Test
    fun resolve_background_fill_skips_qbdlx() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        // qbdlx intentionally unstubbed — it must not be consulted.
        coEvery { youtube.resolve(any(), any()) } returns null
        val track = stubTrack()

        registry().resolve(track, allowYouTube = true, allowYtDlp = false)

        coVerify(exactly = 0) { qbdlx.resolve(any()) }
        coVerify { youtube.resolve(track, allowYtDlp = false) }
    }

    /**
     * qbdlx is a lossless source, so the forceYouTubeFallback test toggle must
     * skip it entirely — that branch routes through YouTube only.
     */
    @Test
    fun resolve_forceYt_branch_skips_qbdlx() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns true
        // the lossless rungs are skipped in the forceYt branch — intentionally unstubbed.
        coEvery { youtube.resolve(any(), any()) } returns null
        val track = stubTrack()

        registry().resolve(track, allowYouTube = true)

        coVerify(exactly = 0) { qbdlx.resolve(any()) }
        coVerify { youtube.resolve(track, allowYtDlp = true) }
    }

    /**
     * The forceYt test toggle skips the lossless rungs entirely and routes through
     * the YouTube resolver only. Verify that branch still forwards
     * `allowYtDlp` to [YouTubeStreamResolver.resolve].
     */
    @Test
    fun resolve_forceYt_branch_passes_allowYtDlp_to_youtube() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns true
        // the lossless rungs are skipped in the forceYt branch — intentionally unstubbed.
        coEvery { youtube.resolve(any(), any()) } returns null
        val track = stubTrack()

        registry().resolve(track, allowYouTube = true, allowYtDlp = false)

        coVerify { youtube.resolve(track, allowYtDlp = false) }
    }

    @Test
    fun `normal foreground chain tries jiosaavn before youtube`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { jiosaavn.resolve(any()) } returns null
        coEvery { youtube.resolve(any(), any()) } returns null
        val track = stubTrack()

        registry().resolve(track, allowYouTube = true, allowYtDlp = true)

        coVerifyOrder {
            jiosaavn.resolve(track)
            youtube.resolve(track, allowYtDlp = true)
        }
    }

    @Test
    fun `jiosaavn hit prevents youtube fallback`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { jiosaavn.resolve(any()) } returns StreamUrl(
            url = "https://aac.saavncdn.com/song_320.mp4",
            expiresAtMs = Long.MAX_VALUE,
            codec = "aac",
            bitrateKbps = 320,
            origin = JioSaavnStreamResolver.ORIGIN,
        )
        val track = stubTrack()

        val result = registry().resolve(track, allowYouTube = true, allowYtDlp = true)

        assertThat(result!!.origin).isEqualTo(JioSaavnStreamResolver.ORIGIN)
        // The fast lane may have run alongside (P3 hedge); the yt-dlp-capable rung must not.
        coVerify(exactly = 0) { youtube.resolve(any(), allowYtDlp = true) }
    }

    @Test
    fun `speculative background fill skips jiosaavn`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { youtube.resolve(any(), any()) } returns null
        val track = stubTrack()

        registry().resolve(track, allowYouTube = true, allowYtDlp = false)

        coVerify(exactly = 0) { jiosaavn.resolve(any()) }
        coVerify { youtube.resolve(track, allowYtDlp = false) }
    }

    @Test
    fun `force youtube diagnostic branch bypasses jiosaavn`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns true
        coEvery { youtube.resolve(any(), any()) } returns null
        val track = stubTrack()

        registry().resolve(track, allowYouTube = true, allowYtDlp = true)

        coVerify(exactly = 0) { jiosaavn.resolve(any()) }
        coVerify { youtube.resolve(track, allowYtDlp = true) }
    }

    /**
     * #429: force-qbdlx must keep the lossy safety net. The reporter had this toggle on while the qbdlx pool was
     * dead — every track resolved through a dead source with no fallback,
     * an infinite spinner on all playback.
     */
    @Test
    fun `force qbdlx branch falls through to jiosaavn then youtube when qbdlx misses`() = runTest {
        coEvery { streamingPreference.isForceQbdlxOnly() } returns true
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { jiosaavn.resolve(any()) } returns null
        coEvery { youtube.resolve(any(), any()) } returns null
        val track = stubTrack()

        registry().resolve(track, allowYouTube = true, allowYtDlp = true)

        coVerify { jiosaavn.resolve(track) }
        coVerify { youtube.resolve(track, allowYtDlp = true) }
    }

    private fun stubTrack(): TrackEntity = TrackEntity(
        id = 1L,
        title = "Title",
        artist = "Artist",
        album = "Album",
        durationMs = 200_000L,
        youtubeId = "abc123",
    )

    /**
     * The Lossless switch governs streaming too (2026-09-05): off means no FLAC anywhere,
     * so the chain skips the lossless sources and streams YouTube. Downloads read the same
     * switch; a user who wants less than FLAC turns it off, and Data saver trims from there on mobile data.
     */
    @Test
    fun lossless_off_skips_qbdlx_and_streams_youtube() = runTest {
        coEvery { losslessPrefs.enabledNow() } returns false
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { youtube.resolve(any(), any()) } returns stubStreamUrl("youtube")
        val track = stubTrack()

        val result = registry().resolve(track, allowYouTube = true)

        assertThat(result?.origin).isEqualTo("youtube")
        coVerify(exactly = 0) { qbdlx.resolve(any()) }
        coVerify { youtube.resolve(track, any()) }
    }

    /** A stale force-qbdlx test toggle must not override the user's Lossless switch. */
    @Test
    fun lossless_off_ignores_a_stale_force_qbdlx_toggle() = runTest {
        coEvery { losslessPrefs.enabledNow() } returns false
        coEvery { streamingPreference.isForceQbdlxOnly() } returns true
        coEvery { youtube.resolve(any(), any()) } returns stubStreamUrl("youtube")
        val track = stubTrack()

        val result = registry().resolve(track, allowYouTube = true)

        assertThat(result?.origin).isEqualTo("youtube")
        coVerify(exactly = 0) { qbdlx.resolve(any()) }
    }

    // ── P3 hedge: the rungs ahead of YouTube no longer serialize its latency ──
    //
    // Measured 2026-09-06 (Pixel 6, lossless on, a YouTube-only video): the
    // relay search missed in 2.0 s, JioSaavn missed in 1.3 s, and only THEN did
    // the YouTube resolve start. The fast lane (one InnerTube round trip and a
    // probe) is cheap enough to start at once and throw away on a lossless hit.

    @Test
    fun `a lossless miss uses the youtube fast lane that ran alongside it`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } coAnswers { delay(2_000); null }
        coEvery { youtube.resolve(any(), allowYtDlp = false) } coAnswers { delay(500); stubStreamUrl("youtube") }
        val track = stubTrack()
        val started = currentTime

        val result = registry(StandardTestDispatcher(testScheduler)).resolve(track)

        assertThat(result?.origin).isEqualTo("youtube")
        // The fast lane's 500 ms hid inside the relay's 2 s; nothing was added after the miss.
        assertThat(currentTime - started).isAtMost(2_000)
        coVerify(exactly = 0) { youtube.resolve(any(), allowYtDlp = true) }
    }

    @Test
    fun `a lossless hit cancels the fast lane`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        // 100 ms of relay work: enough for the fast lane to start and park in its 60 s wait.
        coEvery { qbdlx.resolve(any()) } coAnswers { delay(100); stubStreamUrl("qbdlx") }
        val cancelled = AtomicBoolean(false)
        coEvery { youtube.resolve(any(), allowYtDlp = false) } coAnswers {
            try {
                delay(60_000); null
            } catch (ce: CancellationException) {
                cancelled.set(true); throw ce
            }
        }
        val track = stubTrack()

        val started = currentTime
        val result = registry(StandardTestDispatcher(testScheduler)).resolve(track)
        advanceUntilIdle()

        assertThat(result?.origin).isEqualTo("qbdlx")
        assertThat(cancelled.get()).isTrue()
        // The hit never waited on the lane: 100 ms of relay time, not the lane's 60 s.
        assertThat(currentTime - started).isAtMost(100)
        coVerify(exactly = 0) { youtube.resolve(any(), allowYtDlp = true) }
    }

    @Test
    fun `a fast lane miss still falls back to the full youtube rung`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { youtube.resolve(any(), allowYtDlp = false) } returns null
        coEvery { youtube.resolve(any(), allowYtDlp = true) } returns stubStreamUrl("youtube")
        val track = stubTrack()

        val result = registry(StandardTestDispatcher(testScheduler)).resolve(track)

        assertThat(result?.origin).isEqualTo("youtube")
        coVerifyOrder {
            youtube.resolve(track, allowYtDlp = false)
            youtube.resolve(track, allowYtDlp = true)
        }
    }

    @Test
    fun `jiosaavn keeps its rank over the fast lane when both answer`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { jiosaavn.resolve(any()) } coAnswers {
            delay(300)
            StreamUrl(
                url = "https://aac.saavncdn.com/song_320.mp4", expiresAtMs = Long.MAX_VALUE,
                codec = "aac", bitrateKbps = 320, origin = JioSaavnStreamResolver.ORIGIN,
            )
        }
        coEvery { youtube.resolve(any(), allowYtDlp = false) } returns stubStreamUrl("youtube")
        val track = stubTrack()

        val result = registry(StandardTestDispatcher(testScheduler)).resolve(track)

        assertThat(result?.origin).isEqualTo(JioSaavnStreamResolver.ORIGIN)
        coVerify(exactly = 0) { youtube.resolve(any(), allowYtDlp = true) }
    }

    // ── The diagnostics bundle's "Recent resolves": one line per finished chain walk ──

    @Test
    fun `a served resolve is recorded by source and gates, without its title or url`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns StreamUrl(
            url = "https://streaming-qobuz-std.akamaized.net/file?uid=7&eid=8&fmt=27&hmac=SECRET",
            expiresAtMs = Long.MAX_VALUE,
            codec = "flac",
            origin = "qbdlx",
        )
        coEvery { youtube.resolve(any(), any()) } returns null

        registry().resolve(stubTrack().copy(title = "Secret Song"))

        val r = log.recentResolves().single()
        assertThat(r.trackId).isEqualTo(1L)
        assertThat(r.servedBy).isEqualTo("qbdlx")
        assertThat(r.lossless).isTrue()
        assertThat(r.toString()).doesNotContain("Secret Song")
        assertThat(r.toString()).doesNotContain("akamaized")
    }

    @Test
    fun `a resolve every source missed is recorded as all missed`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { youtube.resolve(any(), any()) } returns null

        val result = registry().resolve(stubTrack(), allowYouTube = true, allowYtDlp = false)

        assertThat(result).isNull()
        val r = log.recentResolves().single()
        assertThat(r.servedBy).isEqualTo("none (all missed)")
    }

    /**
     * With the day's lossless allowance spent the Tidal relay is skipped on purpose: the nulls
     * must not add up to the Home "lossless looks down" banner. The same nulls on a normal day do.
     */
    @Test
    fun `qbdlx nulls on a spent day are not counted toward the lossless-offline banner`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { youtube.resolve(any(), any()) } returns stubStreamUrl("youtube")
        var spent = true
        val quota: LosslessQuota = mockk { every { isSpent() } answers { spent } }
        val health = LosslessSourceHealth()
        val registry = StreamSourceRegistry(
            qbdlx, jiosaavn, youtube, streamingPreference,
            health, losslessPrefs, Dispatchers.IO, log, null, quota,
        )
        repeat(LosslessSourceHealth.LOSSLESS_DOWN_THRESHOLD) { registry.resolve(stubTrack().copy(id = it + 1L)) }
        assertThat(health.losslessLooksDown.first()).isFalse()

        spent = false
        repeat(LosslessSourceHealth.LOSSLESS_DOWN_THRESHOLD) { registry.resolve(stubTrack().copy(id = it + 100L)) }
        assertThat(health.losslessLooksDown.first()).isTrue()
    }

    /** 10-29: the banner said "No lossless right now" while Tidal served every song qbdlx missed. */
    @Test
    fun `songs Tidal serves after qbdlx missed are lossless - no banner - and a Tidal miss too counts`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { youtube.resolve(any(), any()) } returns stubStreamUrl("youtube")
        var tidalServes = true
        val tidal: TidalStreamResolver = mockk {
            coEvery { needsRelay(any()) } returns true
            coEvery { resolve(any()) } answers { if (tidalServes) stubStreamUrl("tidal") else null }
        }
        val health = LosslessSourceHealth()
        val registry = StreamSourceRegistry(
            qbdlx, jiosaavn, youtube, streamingPreference,
            health, losslessPrefs, Dispatchers.IO, log, tidal,
        )
        repeat(LosslessSourceHealth.LOSSLESS_DOWN_THRESHOLD * 2) { registry.resolve(stubTrack().copy(id = it + 1L)) }
        assertThat(health.losslessLooksDown.first()).isFalse()

        tidalServes = false
        repeat(LosslessSourceHealth.LOSSLESS_DOWN_THRESHOLD) { registry.resolve(stubTrack().copy(id = it + 100L)) }
        assertThat(health.losslessLooksDown.first()).isTrue()
    }

    @Test
    fun `a speculative walk stopped before Tidal counts as no miss`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } returns null
        val tidal: TidalStreamResolver = mockk { coEvery { needsRelay(any()) } returns true }
        val health = LosslessSourceHealth()
        val registry = StreamSourceRegistry(
            qbdlx, jiosaavn, youtube, streamingPreference,
            health, losslessPrefs, Dispatchers.IO, log, tidal,
        )
        repeat(LosslessSourceHealth.LOSSLESS_DOWN_THRESHOLD) {
            registry.resolve(stubTrack().copy(id = it + 1L), speculative = true)
        }
        assertThat(health.losslessLooksDown.first()).isFalse()
    }

    @Test
    fun `a cancelled resolve is not an outcome and is never recorded`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } throws CancellationException("preempted")
        coEvery { youtube.resolve(any(), any()) } returns null

        val outcome = runCatching { registry().resolve(stubTrack()) }

        assertThat(outcome.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        assertThat(log.recentResolves()).isEmpty()
    }

    /**
     * The deadline is an outcome, not a cancellation: callers get null (a miss) and say
     * "Couldn't find this track". A TimeoutCancellationException reached them as "a newer
     * tap preempted us" and the 45 s wait ended in silence.
     */
    @Test
    fun `a resolve that hits its deadline is a recorded miss, not a cancellation`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } coAnswers { delay(LazyResolvingDataSource.RESOLVE_DEADLINE_MS * 2); null }
        coEvery { youtube.resolve(any(), any()) } returns null

        val outcome = runCatching { registry(StandardTestDispatcher(testScheduler)).resolve(stubTrack()) }

        assertThat(outcome.exceptionOrNull()).isNull()
        assertThat(outcome.getOrNull()).isNull()
        assertThat(log.recentResolves().single().servedBy).isEqualTo("none (timed out)")
    }

    // -- Debug-only "Test: skip Qobuz (Tidal first)" --
    // The debug gate itself lives in StreamingPreference.isSkipQobuz (StreamingPreferenceTest);
    // here the registry sees the gated answer.

    @Test
    fun `skip-Qobuz on drops qbdlx and Tidal serves first`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { streamingPreference.isSkipQobuz() } returns true
        coEvery { qbdlx.resolve(any()) } returns stubStreamUrl("qbdlx")
        coEvery { youtube.resolve(any(), any()) } returns null
        val tidal: TidalStreamResolver = mockk {
            coEvery { resolve(any()) } returns stubStreamUrl("tidal")
        }

        val result = registryWithTidal(tidal).resolve(stubTrack())

        assertThat(result!!.origin).isEqualTo("tidal")
        coVerify(exactly = 0) { qbdlx.resolve(any()) }
    }

    @Test
    fun `skip-Qobuz on keeps the lossy fallbacks after a Tidal miss`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { streamingPreference.isSkipQobuz() } returns true
        coEvery { youtube.resolve(any(), any()) } returns stubStreamUrl("youtube")
        val tidal: TidalStreamResolver = mockk {
            coEvery { resolve(any()) } returns null
        }

        val result = registryWithTidal(tidal).resolve(stubTrack())

        assertThat(result!!.origin).isEqualTo("youtube")
        coVerify(exactly = 0) { qbdlx.resolve(any()) }
        coVerify { tidal.resolve(any()) }
        coVerify { jiosaavn.resolve(any()) }
    }

    @Test
    fun `skip-Qobuz on keeps prefer Tidal AAC ahead of Tidal FLAC`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { streamingPreference.isSkipQobuz() } returns true
        coEvery { youtube.resolve(any(), any()) } returns null
        val tidal: TidalStreamResolver = mockk {
            coEvery { resolveAacOnly(any()) } returns null
            coEvery { resolve(any()) } returns stubStreamUrl("tidal")
        }

        val result = registryPreferringAac(tidal, prefer = true).resolve(stubTrack())

        assertThat(result!!.origin).isEqualTo("tidal")
        coVerifyOrder {
            tidal.resolveAacOnly(any())
            tidal.resolve(any())
        }
        coVerify(exactly = 0) { qbdlx.resolve(any()) }
    }

    @Test
    fun `skip-Qobuz off (or a release build, where it reads false) keeps Qobuz first`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { streamingPreference.isSkipQobuz() } returns false
        coEvery { qbdlx.resolve(any()) } returns stubStreamUrl("qbdlx")
        coEvery { youtube.resolve(any(), any()) } returns null
        val tidal: TidalStreamResolver = mockk {
            coEvery { resolve(any()) } returns stubStreamUrl("tidal")
        }

        val result = registryWithTidal(tidal).resolve(stubTrack())

        assertThat(result!!.origin).isEqualTo("qbdlx")
        coVerify(exactly = 0) { tidal.resolve(any()) }
    }

    // -- The user's own Tidal server leads (LosslessAvailability.ownTidalFirst) --
    // The real rule, read from what the user has set up, at the streaming tier the policy gives.

    /** The user's own Qobuz login, besides their Tidal server; none by default. */
    private val ownQobuzLogin = MutableStateFlow(false)

    private fun registryWithOwnTidal(
        tidal: TidalStreamResolver,
        tier: LosslessQualityTier = LosslessQualityTier.HI_RES,
        tidalAac: Boolean = true,
        dataSaver: Boolean = false,
    ): StreamSourceRegistry {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { losslessPrefs.tidalAacFallbackNow() } returns tidalAac
        every { losslessPrefs.bitchordEndpoint } returns MutableStateFlow<String?>("https://tidal.mine.example")
        val availability = LosslessAvailability(
            credentialStore = mockk<QbdlxCredentialStore> {
                every { hasLogin } returns ownQobuzLogin
                every { connectedEmailFlow } returns MutableStateFlow<String?>(null)
            },
            config = mockk<LosslessConfigFetcher> {
                every { tidalRelay } returns MutableStateFlow<TidalRelay?>(TidalRelay("https://tidal.stash.example", null))
            },
            own = com.stash.data.download.lossless.tidal.OwnTidalServer(com.stash.core.addons.NoUserAddons, losslessPrefs),
        )
        return StreamSourceRegistry(
            qbdlx, jiosaavn, youtube, streamingPreference,
            LosslessSourceHealth(), losslessPrefs, Dispatchers.IO, log, tidal,
            qualityPolicy = mockk<StreamQualityPolicy> {
                coEvery { streamingTier() } returns tier
                coEvery { preferTidalAac() } returns false
                coEvery { preferCloudCopies() } returns false
                coEvery { dataSaverApplies() } returns dataSaver
            },
            availability = availability,
        )
    }

    @Test
    fun `own Tidal server and no own Qobuz - Tidal is asked before qbdlx`() = runTest {
        coEvery { qbdlx.resolve(any()) } returns stubStreamUrl("qbdlx")
        coEvery { youtube.resolve(any(), any()) } returns null
        val tidal: TidalStreamResolver = mockk { coEvery { resolveLossless(any()) } returns stubStreamUrl("tidal") }

        val result = registryWithOwnTidal(tidal).resolve(stubTrack())

        assertThat(result!!.origin).isEqualTo("tidal")
        coVerify(exactly = 0) { qbdlx.resolve(any()) }
    }

    /** #774 x #751: the own server would lead, but Data saver applies, so no lossless rung is asked at all (no FLAC on a metered network). */
    @Test
    fun `own Tidal server first - where Data saver applies neither it nor qbdlx is asked`() = runTest {
        coEvery { qbdlx.resolve(any()) } returns stubStreamUrl("qbdlx")
        coEvery { jiosaavn.resolve(any()) } returns null
        coEvery { youtube.resolve(any(), any()) } returns stubStreamUrl("youtube")
        val tidal: TidalStreamResolver = mockk {
            coEvery { resolveLossless(any()) } returns stubStreamUrl("tidal")
            coEvery { resolve(any()) } returns stubStreamUrl("tidal")
        }

        val result = registryWithOwnTidal(tidal, dataSaver = true).resolve(stubTrack())

        assertThat(result!!.origin).isEqualTo("youtube")
        coVerify(exactly = 0) { tidal.resolveLossless(any()) }
        coVerify(exactly = 0) { tidal.resolve(any()) }
        coVerify(exactly = 0) { qbdlx.resolve(any()) }
    }

    @Test
    fun `own Tidal server first - a miss falls back to qbdlx, then to the server's AAC`() = runTest {
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { youtube.resolve(any(), any()) } returns null
        val tidal: TidalStreamResolver = mockk {
            coEvery { resolveLossless(any()) } returns null
            coEvery { resolve(any()) } returns aacStream()
        }

        val result = registryWithOwnTidal(tidal).resolve(stubTrack())

        assertThat(result!!.codec).isEqualTo("aac")
        coVerifyOrder {
            tidal.resolveLossless(any())
            qbdlx.resolve(any())
            tidal.resolve(any())
        }
    }

    /** Tidal's AAC for a CD-only song must not stand in for a FLAC Qobuz still has. */
    @Test
    fun `own Tidal server first never serves its AAC ahead of a Qobuz FLAC`() = runTest {
        coEvery { qbdlx.resolve(any()) } returns stubStreamUrl("qbdlx")
        coEvery { youtube.resolve(any(), any()) } returns null
        val tidal: TidalStreamResolver = mockk {
            coEvery { resolveLossless(any()) } returns null // a CD-only song: no FLAC from this server
            coEvery { resolve(any()) } returns aacStream()
        }

        val result = registryWithOwnTidal(tidal).resolve(stubTrack())

        assertThat(result!!.origin).isEqualTo("qbdlx")
        coVerify(exactly = 0) { tidal.resolve(any()) }
    }

    @Test
    fun `own Tidal server first with Tidal AAC off asks it once, FLAC only`() = runTest {
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { youtube.resolve(any(), any()) } returns stubStreamUrl("youtube")
        val tidal: TidalStreamResolver = mockk { coEvery { resolveLossless(any()) } returns null }

        val result = registryWithOwnTidal(tidal, tidalAac = false).resolve(stubTrack())

        assertThat(result!!.origin).isEqualTo("youtube")
        coVerify(exactly = 1) { tidal.resolveLossless(any()) }
        coVerify(exactly = 0) { tidal.resolve(any()) }
    }

    @Test
    fun `own Tidal server and own Qobuz - the chain is unchanged, qbdlx then Tidal`() = runTest {
        ownQobuzLogin.value = true
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { youtube.resolve(any(), any()) } returns null
        val tidal: TidalStreamResolver = mockk { coEvery { resolve(any()) } returns stubStreamUrl("tidal") }

        val result = registryWithOwnTidal(tidal).resolve(stubTrack())

        assertThat(result!!.origin).isEqualTo("tidal")
        coVerifyOrder {
            qbdlx.resolve(any())
            tidal.resolve(any())
        }
        coVerify(exactly = 0) { tidal.resolveLossless(any()) }
    }

    /**
     * Tidal has no quality setting: it serves its best, usually 24-bit (2.5 to 5 times CD's data),
     * where qbdlx asks for the tier. CD is mobile data's default, and every Save Data stream.
     */
    @Test
    fun `own Tidal server at CD quality - qbdlx keeps the lead, the server right after`() = runTest {
        coEvery { qbdlx.resolve(any()) } returns null
        coEvery { youtube.resolve(any(), any()) } returns null
        val tidal: TidalStreamResolver = mockk { coEvery { resolve(any()) } returns stubStreamUrl("tidal") }

        val result = registryWithOwnTidal(tidal, tier = LosslessQualityTier.CD).resolve(stubTrack())

        assertThat(result!!.origin).isEqualTo("tidal")
        coVerifyOrder {
            qbdlx.resolve(any())
            tidal.resolve(any())
        }
        coVerify(exactly = 0) { tidal.resolveLossless(any()) }
    }

    @Test
    fun `own Tidal server at CD quality - a Qobuz FLAC plays without asking it`() = runTest {
        coEvery { qbdlx.resolve(any()) } returns stubStreamUrl("qbdlx")
        coEvery { youtube.resolve(any(), any()) } returns null
        val tidal: TidalStreamResolver = mockk()

        val result = registryWithOwnTidal(tidal, tier = LosslessQualityTier.CD).resolve(stubTrack())

        assertThat(result!!.origin).isEqualTo("qbdlx")
        coVerify(exactly = 0) { tidal.resolveLossless(any()) }
        coVerify(exactly = 0) { tidal.resolve(any()) }
    }

    /** The look-ahead stop spares Stash's shared pool; in the lead it would prefetch no song at all. */
    @Test
    fun `a look-ahead asks the user's own Tidal server when it leads`() = runTest {
        coEvery { qbdlx.resolve(any()) } returns stubStreamUrl("qbdlx")
        coEvery { youtube.resolve(any(), any()) } returns null
        val tidal: TidalStreamResolver = mockk { coEvery { resolveLossless(any()) } returns stubStreamUrl("tidal") }

        val result = registryWithOwnTidal(tidal)
            .resolve(stubTrack(), allowYouTube = true, allowYtDlp = true, speculative = true)

        assertThat(result!!.origin).isEqualTo("tidal")
        coVerify(exactly = 0) { tidal.needsRelay(any()) }
        coVerify(exactly = 0) { qbdlx.resolve(any()) }
    }

    @Test
    fun `the background fill asks no Tidal server, leading or not`() = runTest {
        coEvery { youtube.resolve(any(), any()) } returns null
        val tidal: TidalStreamResolver = mockk()

        registryWithOwnTidal(tidal).resolve(stubTrack(), allowYouTube = true, allowYtDlp = false)

        coVerify(exactly = 0) { tidal.resolveLossless(any()) }
        coVerify(exactly = 0) { tidal.resolve(any()) }
        coVerify(exactly = 0) { qbdlx.resolve(any()) }
    }

    // ------------------------------------------------------------------- A play and the look-ahead of its song, at the same time

    /**
     * Pixel 5, 2026-12-29: a skip to a song whose look-ahead was running asked for it a second time, and YouTube stood in 15 to
     * 22 s after the first ask had brought its FLAC.
     */
    @Test
    fun `a play takes what its song's look-ahead is about to find, and asks nobody a second time`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } coAnswers { delay(12_000); stubStreamUrl("qbdlx") }
        coEvery { youtube.resolve(any(), any()) } returns null
        val registry = registry(StandardTestDispatcher(testScheduler))

        val ahead = async { registry.resolve(stubTrack(), speculative = true) }
        delay(5_000)
        val played = async { registry.resolve(stubTrack()) }

        assertThat(played.await()!!.origin).isEqualTo("qbdlx")
        assertThat(currentTime).isEqualTo(12_000)
        assertThat(ahead.await()!!.origin).isEqualTo("qbdlx")
        coVerify(exactly = 1) { qbdlx.resolve(any()) }
    }

    @Test
    fun `a play whose look-ahead found nothing, or takes too long, looks for itself`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { youtube.resolve(any(), any()) } returns null
        val registry = registry(StandardTestDispatcher(testScheduler))
        var asks = 0

        coEvery { qbdlx.resolve(any()) } coAnswers { delay(3_000); if (asks++ == 0) null else stubStreamUrl("qbdlx") }
        async { registry.resolve(stubTrack(), speculative = true) }
        delay(1_000)
        assertThat(registry.resolve(stubTrack())!!.origin).isEqualTo("qbdlx")
        assertThat(asks).isEqualTo(2)

        // Stuck: the play waits a while for it, never for good.
        asks = 0
        coEvery { qbdlx.resolve(any()) } coAnswers { if (asks++ == 0) delay(40_000) else delay(1_000); stubStreamUrl("qbdlx") }
        async { registry.resolve(stubTrack().copy(id = 77L), speculative = true) }
        delay(1_000)
        val from = currentTime
        assertThat(registry.resolve(stubTrack().copy(id = 77L))!!.origin).isEqualTo("qbdlx")
        assertThat(currentTime - from).isEqualTo(26_000)
    }

    @Test
    fun `a look-ahead waits for the real play of its song instead of walking beside it`() = runTest {
        coEvery { streamingPreference.isForceYouTubeFallback() } returns false
        coEvery { qbdlx.resolve(any()) } coAnswers { delay(4_000); stubStreamUrl("qbdlx") }
        coEvery { youtube.resolve(any(), any()) } returns null
        val registry = registry(StandardTestDispatcher(testScheduler))

        val played = async { registry.resolve(stubTrack()) }
        delay(1_000)
        assertThat(registry.resolve(stubTrack(), speculative = true)!!.origin).isEqualTo("qbdlx")
        assertThat(played.await()!!.origin).isEqualTo("qbdlx")
        coVerify(exactly = 1) { qbdlx.resolve(any()) }
    }
}
