package com.stash.data.download.lossless.qbdlx

import com.google.common.truth.Truth.assertThat
import com.stash.data.download.lossless.AggregatorRateLimiter
import com.stash.data.download.lossless.LosslessAvailability
import com.stash.data.download.lossless.LosslessQualityTier
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.lossless.RateLimitState
import com.stash.data.download.lossless.TrackQuery
import com.stash.data.download.lossless.searchTerms
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * [QbdlxQobuzSource] after the pool: catalog search is tokenless and the file URL
 * comes from [QbdlxFileUrlRouter]. The real QobuzCandidateMatcher scores real
 * [QbdlxTrack]s so matching runs end-to-end.
 */
class QbdlxQobuzSourceTest {
    private val apiClient: QbdlxApiClient = mockk()
    private val router: QbdlxFileUrlRouter = mockk()
    private val availability: LosslessAvailability = mockk()
    private val rateLimiter: AggregatorRateLimiter = mockk(relaxUnitFun = true)
    private val prefs: LosslessSourcePreferences = mockk()
    private fun source() = QbdlxQobuzSource(apiClient, router, availability, rateLimiter, prefs)
    private val sid = QbdlxQobuzSource.SOURCE_ID
    private val notBroken = RateLimitState(2.0, 0L, isCircuitBroken = false, msUntilUnblock = 0L, recentFailures = 0)
    private val query = TrackQuery(artist = "John Frusciante", title = "Murderers", isrc = "USWB10003085", durationMs = 160_000)
    private fun candidate(id: Long = 42) = QbdlxTrack(
        id = id, title = "Murderers", isrc = "USWB10003085", duration = 160, streamable = true,
        performer = QbdlxPerformer("John Frusciante"), maximumBitDepth = 16, maximumSamplingRate = 44.1f,
        album = QbdlxAlbum(QbdlxImage(large = "https://art/large.jpg")),
    )
    private fun ok(url: String = "https://cdn/file?fmt=27") = QbdlxResolveResult.Ok(url, "flac", 24, 96_000)

    private fun enabledAndAcquired() {
        coEvery { availability.qbdlxEnabledNow() } returns true
        coEvery { availability.fileUrlAvailableNow() } returns true
        coEvery { prefs.qualityTierNow() } returns LosslessQualityTier.MAX
        coEvery { rateLimiter.stateOf(sid) } returns notBroken
        coEvery { rateLimiter.acquire(sid) } returns true
    }

    @Test fun `match yields SourceResult with the response format`() = runTest {
        enabledAndAcquired()
        coEvery { apiClient.search(any()) } returns listOf(candidate())
        coEvery { router.getFileUrl(42, 27) } returns ok()
        val r = source().resolve(query)!!
        assertThat(r.sourceId).isEqualTo("qbdlx_qobuz")
        assertThat(r.downloadUrl).isEqualTo("https://cdn/file?fmt=27")
        assertThat(r.confidence).isEqualTo(0.95f) // ISRC match → QobuzCandidateMatcher's 0.95 short-circuit
        assertThat(r.format.bitsPerSample).isEqualTo(24)
        assertThat(r.format.sampleRateHz).isEqualTo(96_000)
        assertThat(r.coverArtUrl).isEqualTo("https://art/large.jpg")
        coVerify { rateLimiter.reportSuccess(sid) }
    }

    @Test fun `a match says what Qobuz calls the recording, for what it is shown as`() = runTest {
        enabledAndAcquired()
        coEvery { apiClient.search(any()) } returns listOf(
            candidate().copy(album = QbdlxAlbum(QbdlxImage(large = "https://art/large.jpg"), title = "The Will to Death")),
        )
        coEvery { router.getFileUrl(42, 27) } returns ok()

        val catalog = source().resolve(query)!!.catalog!!

        assertThat(catalog.title).isEqualTo("Murderers")
        assertThat(catalog.artist).isEqualTo("John Frusciante")
        assertThat(catalog.album).isEqualTo("The Will to Death")
        assertThat(catalog.coverArtUrl).isEqualTo("https://art/large.jpg")
    }

    @Test fun `Qobuz's separate version field stays in the title it is shown under`() {
        // Qobuz keeps "Live" out of the title; dropping it would show a live take as the studio song.
        assertThat(QbdlxQobuzSource.titleWithVersion("Song", "Live")).isEqualTo("Song (Live)")
        assertThat(QbdlxQobuzSource.titleWithVersion("Song", "Remastered 2011")).isEqualTo("Song (Remastered 2011)")
        assertThat(QbdlxQobuzSource.titleWithVersion("Song (Taylor's Version)", "Taylor's Version")).isEqualTo("Song (Taylor's Version)")
        assertThat(QbdlxQobuzSource.titleWithVersion("Song - Acoustic", "acoustic")).isEqualTo("Song - Acoustic")
        assertThat(QbdlxQobuzSource.titleWithVersion(" Song ", null)).isEqualTo("Song")
        assertThat(QbdlxQobuzSource.titleWithVersion("Song", " ")).isEqualTo("Song")
        assertThat(QbdlxQobuzSource.catalogOf(QbdlxTrack(title = " "), art = null)).isNull()
    }

    @Test fun `no file-url path available - returns null with ZERO catalog calls`() = runTest {
        enabledAndAcquired()
        coEvery { availability.fileUrlAvailableNow() } returns false
        assertThat(source().resolve(query)).isNull()
        coVerify(exactly = 0) { apiClient.search(any()) }
        coVerify(exactly = 0) { router.getFileUrl(any(), any()) }
    }

    @Test fun `disabled when availability says no`() = runTest {
        coEvery { availability.qbdlxEnabledNow() } returns false
        coEvery { rateLimiter.stateOf(sid) } returns notBroken
        assertThat(source().isEnabled()).isFalse()
        assertThat(source().isEnabledForStreaming()).isFalse()
    }

    @Test fun `TokenDead and RegionLocked both yield null (next rung)`() = runTest {
        enabledAndAcquired()
        coEvery { apiClient.search(any()) } returns listOf(candidate())
        coEvery { router.getFileUrl(42, 27) } returns QbdlxResolveResult.TokenDead
        assertThat(source().resolve(query)).isNull()
        coEvery { router.getFileUrl(42, 27) } returns QbdlxResolveResult.RegionLocked
        assertThat(source().resolve(query)).isNull()
    }

    @Test fun `router null (all bases cooled mid-resolve) yields null without a breaker failure`() = runTest {
        enabledAndAcquired()
        coEvery { apiClient.search(any()) } returns listOf(candidate())
        coEvery { router.getFileUrl(42, 27) } returns null
        assertThat(source().resolve(query)).isNull()
        coVerify(exactly = 0) { rateLimiter.reportFailure(sid) }
    }

    @Test fun `catalog 401 after self-heal is a plain miss, not a breaker failure`() = runTest {
        enabledAndAcquired()
        coEvery { apiClient.search(any()) } throws QbdlxAuthException(401)
        assertThat(source().resolve(query)).isNull()
        coVerify(exactly = 0) { rateLimiter.reportFailure(sid) }
    }

    // ── 48 kHz: Qobuz has no code for it ─────────────────────────────────

    private fun at48(masterKhz: Float) {
        enabledAndAcquired()
        coEvery { prefs.qualityTierNow() } returns LosslessQualityTier.HI_RES_48
        coEvery { apiClient.search(any()) } returns listOf(candidate().copy(maximumBitDepth = 24, maximumSamplingRate = masterKhz))
    }

    private val cdFile = QbdlxResolveResult.Ok("https://cdn/cd", "flac", 16, 44_100)

    @Test fun `at 48 kHz a master within it comes in 24-bit`() = runTest {
        at48(masterKhz = 48f)
        coEvery { router.getFileUrl(42, 7) } returns QbdlxResolveResult.Ok("https://cdn/hires", "flac", 24, 48_000)
        assertThat(source().resolve(query)!!.downloadUrl).isEqualTo("https://cdn/hires")
        coVerify(exactly = 1) { router.getFileUrl(any(), any()) }
    }

    @Test fun `at 48 kHz a higher master is asked for in CD at once`() = runTest {
        at48(masterKhz = 96f)
        coEvery { router.getFileUrl(42, 6) } returns cdFile
        assertThat(source().resolve(query)!!.format.sampleRateHz).isEqualTo(44_100)
        coVerify(exactly = 1) { router.getFileUrl(any(), any()) }
    }

    @Test fun `at 48 kHz an answer above it is asked for again in CD, and stands when there is none`() = runTest {
        at48(masterKhz = 0f) // the catalog doesn't say
        coEvery { router.getFileUrl(42, 7) } returns ok("https://cdn/96")
        coEvery { router.getFileUrl(42, 6) } returns cdFile
        assertThat(source().resolve(query)!!.downloadUrl).isEqualTo("https://cdn/cd")

        coEvery { router.getFileUrl(42, 6) } returns null
        assertThat(source().resolve(query)!!.downloadUrl).isEqualTo("https://cdn/96")
    }

    @Test fun `Hi-Res leaves the 96 kHz ceiling to Qobuz's own code`() = runTest {
        at48(masterKhz = 192f)
        coEvery { prefs.qualityTierNow() } returns LosslessQualityTier.HI_RES
        coEvery { router.getFileUrl(42, 7) } returns ok("https://cdn/96")
        assertThat(source().resolve(query)!!.downloadUrl).isEqualTo("https://cdn/96")
        coVerify(exactly = 1) { router.getFileUrl(any(), any()) }
    }

    @Test fun `streaming tier is honoured on resolveImmediate`() = runTest {
        enabledAndAcquired()
        coEvery { apiClient.search(any()) } returns listOf(candidate())
        coEvery { router.getFileUrl(42, 6) } returns ok()
        assertThat(source().resolveImmediate(query, requestedQuality = 6)).isNotNull()
        coVerify(exactly = 0) { rateLimiter.acquire(sid) }
    }

    @Test fun `no candidate over threshold - null, search reported success`() = runTest {
        enabledAndAcquired()
        coEvery { apiClient.search(any()) } returns listOf(candidate().copy(title = "Completely Different", isrc = null))
        assertThat(source().resolve(query)).isNull()
        coVerify(exactly = 0) { router.getFileUrl(any(), any()) }
        coVerify { rateLimiter.reportSuccess(sid) }
    }

    @Test fun `429 reports rate limited not failure`() = runTest {
        enabledAndAcquired()
        coEvery { apiClient.search(any()) } throws QbdlxApiException(429, "Too Many Requests")
        assertThat(source().resolve(query)).isNull()
        coVerify { rateLimiter.reportRateLimited(sid) }
        coVerify(exactly = 0) { rateLimiter.reportFailure(sid) }
    }

    @Test fun `cancellation propagates and is not swallowed as a failure`() = runTest {
        enabledAndAcquired()
        coEvery { apiClient.search(any()) } throws CancellationException("cancelled")
        var propagated = false
        try { source().resolve(query) } catch (e: CancellationException) { propagated = true }
        assertThat(propagated).isTrue()
        coVerify(exactly = 0) { rateLimiter.reportFailure(sid) }
    }

    @Test fun `resolveImmediate succeeds even when circuit broken and bypasses acquire`() = runTest {
        enabledAndAcquired()
        coEvery { rateLimiter.stateOf(sid) } returns
            RateLimitState(0.0, 0L, isCircuitBroken = true, msUntilUnblock = 60_000L, recentFailures = 5)
        coEvery { apiClient.search(any()) } returns listOf(candidate())
        coEvery { router.getFileUrl(42, 27) } returns ok()
        assertThat(source().resolveImmediate(query)).isNotNull()
        coVerify(exactly = 0) { rateLimiter.acquire(any()) }
        coVerify { rateLimiter.reportSuccess(sid) }
    }

    @Test fun `second search term is tried when the first misses`() = runTest {
        enabledAndAcquired()
        val q = query.copy(isrc = null, artist = "John Frusciante, Josh Klinghoffer") // → two search terms
        coEvery { apiClient.search(match { it.contains(",") }) } returns emptyList()
        coEvery { apiClient.search(match { !it.contains(",") }) } returns listOf(candidate())
        coEvery { router.getFileUrl(42, 27) } returns ok()
        assertThat(source().resolve(q)).isNotNull()
        coVerify(exactly = 2) { apiClient.search(any()) }
    }

    @Test fun `an ISRC miss falls back to artist and title`() = runTest {
        // Qobuz filed the recording under a reissue ISRC: the ISRC search finds nothing.
        enabledAndAcquired()
        coEvery { apiClient.search(query.isrc!!) } returns emptyList()
        coEvery { apiClient.search("John Frusciante Murderers") } returns
            listOf(candidate(7).copy(isrc = "USWB19990001"))
        coEvery { router.getFileUrl(7, 27) } returns ok()

        val r = source().resolve(query)

        assertThat(r?.sourceTrackId).isEqualTo("7")
    }

    @Test fun `twins go to the explicit one unless the row is known clean`() = runTest {
        // Same title, artist and length, so the same score; the clean one is listed first.
        enabledAndAcquired()
        val song = query.copy(isrc = null)
        coEvery { apiClient.search(any()) } returns listOf(
            candidate(1).copy(isrc = null, explicit = false),
            candidate(2).copy(isrc = null, explicit = true),
        )
        coEvery { router.getFileUrl(any(), 27) } returns ok()

        assertThat(source().resolve(song)?.sourceTrackId).isEqualTo("2")
        assertThat(source().resolve(song.copy(explicit = true))?.sourceTrackId).isEqualTo("2")
        assertThat(source().resolve(song.copy(explicit = false))?.sourceTrackId).isEqualTo("1")
    }

    @Test fun `an ISRC hit costs one catalog search`() = runTest {
        enabledAndAcquired()
        coEvery { apiClient.search(any()) } returns listOf(candidate())
        coEvery { router.getFileUrl(42, 27) } returns ok()

        assertThat(source().resolve(query)).isNotNull()

        coVerify(exactly = 1) { apiClient.search(any()) }
        coVerify(exactly = 1) { apiClient.search(query.isrc!!) }
    }

    @Test fun `isEnabled is false while the breaker is open even when configured`() = runTest {
        coEvery { availability.qbdlxEnabledNow() } returns true
        coEvery { rateLimiter.stateOf(sid) } returns notBroken.copy(isCircuitBroken = true)
        assertThat(source().isEnabled()).isFalse()
        assertThat(source().isEnabledForStreaming()).isTrue()
    }

    // ── Search terms are asked at once, read in priority order ──────────────
    // 2026-09-06 (Pixel 6): a track the catalog lacks cost two SEQUENTIAL
    // catalog searches, 1.1 s then 0.9 s, before the chain moved on.

    private val twoTermQuery = TrackQuery(artist = "John Frusciante, Josh Klinghoffer", title = "Murderers", isrc = null, durationMs = 160_000)
    private val twoTerms: List<String> = twoTermQuery.searchTerms()
    private fun duo(id: Long) = candidate(id).copy(isrc = null, performer = QbdlxPerformer("John Frusciante, Josh Klinghoffer"))

    @Test fun `a hit on the second term does not wait behind a sequential first search`() = runTest {
        enabledAndAcquired()
        coEvery { apiClient.search(twoTerms[0]) } coAnswers { delay(1_000); emptyList() }
        coEvery { apiClient.search(twoTerms[1]) } coAnswers { delay(100); listOf(duo(2)) }
        coEvery { router.getFileUrl(2, 27) } returns ok()
        val started = currentTime

        val r = source().resolve(twoTermQuery)

        assertThat(r?.sourceTrackId).isEqualTo("2")
        assertThat(currentTime - started).isEqualTo(1_000) // sequential would be 1_100
    }

    @Test fun `the first term outranks the second even when it answers later`() = runTest {
        enabledAndAcquired()
        coEvery { apiClient.search(twoTerms[0]) } coAnswers { delay(1_000); listOf(duo(1)) }
        coEvery { apiClient.search(twoTerms[1]) } coAnswers { delay(100); listOf(duo(2)) }
        coEvery { router.getFileUrl(1, 27) } returns ok()

        val r = source().resolve(twoTermQuery)

        assertThat(r?.sourceTrackId).isEqualTo("1")
    }

    @Test fun `a miss costs the slowest search, not the sum`() = runTest {
        enabledAndAcquired()
        coEvery { apiClient.search(twoTerms[0]) } coAnswers { delay(1_000); emptyList() }
        coEvery { apiClient.search(twoTerms[1]) } coAnswers { delay(900); emptyList() }
        val started = currentTime

        val r = source().resolve(twoTermQuery)

        assertThat(r).isNull()
        assertThat(currentTime - started).isEqualTo(1_000) // sequential would be 1_900
    }
}

