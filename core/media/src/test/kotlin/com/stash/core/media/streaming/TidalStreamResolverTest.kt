package com.stash.core.media.streaming

import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.model.StatedLevel
import com.stash.data.download.lossless.LosslessQualityTier
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.lossless.tidal.TidalClient
import com.stash.data.download.lossless.tidal.TidalStream
import com.stash.data.download.lossless.tidal.TidalLookup
import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Test

class TidalStreamResolverTest {

    private val client: TidalClient = mockk {
        coEvery { isConfigured() } returns true
        coEvery { resolve(any(), any(), any()) } returns null
    }

    /** The streaming tier of the network the phone is on; each test that cares sets it. */
    private var streamingTier = LosslessQualityTier.HI_RES
    private val quality: StreamQualityPolicy = mockk { coEvery { streamingTier() } answers { streamingTier } }

    /** "CD means CD" (decision D15, review-881 M5): the rung tells the client when the listener chose CD. */
    @Test
    fun `the streaming tier decides whether Tidal is asked for CD only`() = runTest {
        val prefs: LosslessSourcePreferences = mockk { coEvery { tidalAacFallbackNow() } returns true }
        val track = TrackEntity(title = "Get Lucky", artist = "Daft Punk")
        for ((tier, cdOnly) in listOf(LosslessQualityTier.CD to true, LosslessQualityTier.HI_RES to false, LosslessQualityTier.MAX to false)) {
            streamingTier = tier
            TidalStreamResolver(client, prefs, quality).resolve(track)
            coVerify(exactly = 1) { client.resolve(any(), allowAac = true, cdOnly = cdOnly) }
            TidalStreamResolver(client, prefs, quality).resolveLossless(track)
            coVerify(exactly = 1) { client.resolve(any(), allowAac = false, cdOnly = cdOnly) }
            io.mockk.clearMocks(client, answers = false)
        }
    }

    @Test
    fun `the Tidal AAC switch decides whether streaming asks for AAC`() = runTest {
        for (on in listOf(true, false)) {
            val prefs: LosslessSourcePreferences = mockk { coEvery { tidalAacFallbackNow() } returns on }
            TidalStreamResolver(client, prefs, quality).resolve(TrackEntity(title = "Get Lucky", artist = "Daft Punk"))
            coVerify { client.resolve(any(), allowAac = on) }
        }
    }

    /** Leading the chain, ahead of Qobuz, an AAC answer would stand in for a FLAC Qobuz still has. */
    @Test
    fun `the lossless-only resolve never asks for AAC, whatever the switch says`() = runTest {
        val prefs: LosslessSourcePreferences = mockk { coEvery { tidalAacFallbackNow() } returns true }

        TidalStreamResolver(client, prefs, quality).resolveLossless(TrackEntity(title = "Get Lucky", artist = "Daft Punk"))

        coVerify(exactly = 1) { client.resolve(any(), allowAac = false) }
        coVerify(exactly = 0) { client.resolve(any(), allowAac = true) }
    }

    private val track = TrackEntity(title = "Get Lucky", artist = "Daft Punk")
    private val prefs: LosslessSourcePreferences = mockk { coEvery { tidalAacFallbackNow() } returns false }

    private fun stream(codec: String) = TidalStream(
        url = "https://cdn.example/a.mp4", isDash = false, bitDepth = 0, sampleRateHz = 44_100,
        bitrateKbps = 320, coverArtUrl = null, expiresAtMs = Long.MAX_VALUE, codec = codec,
    )

    /** Prefer Tidal AAC asks in AAC download mode (aac=only), whatever the "AAC when no FLAC" switch says. */
    @Test
    fun `prefer-AAC asks the relay in aac=only mode and labels it Tidal AAC`() = runTest {
        coEvery { client.lookup(any(), allowAac = true, cacheOnly = false, aacOnly = true) } returns TidalLookup.Found(stream("aac"))

        val s = TidalStreamResolver(client, prefs, quality).resolveAacOnly(track)!!

        assertThat(s.codec).isEqualTo("aac")
        assertThat(s.origin).isEqualTo("tidal")
        assertThat(s.bitrateKbps).isEqualTo(320)
        assertThat(s.bitsPerSample).isNull()
        coVerify(exactly = 1) { client.lookup(any(), allowAac = true, cacheOnly = false, aacOnly = true) }
    }

    /** Loudness normalization plays a stream by what its service says; an answer without it plays as it is. */
    @Test
    fun `how loud Tidal says the song is goes with its stream, FLAC and AAC`() = runTest {
        for (level in listOf(StatedLevel(-7.9f, -0.9f), null)) {
            coEvery { client.resolve(any(), any(), any()) } returns stream("flac").copy(level = level)
            coEvery { client.lookup(any(), allowAac = true, cacheOnly = false, aacOnly = true) } returns TidalLookup.Found(stream("aac").copy(level = level))
            val resolver = TidalStreamResolver(client, prefs, quality)
            assertThat(resolver.resolve(track)!!.level).isEqualTo(level)
            assertThat(resolver.resolveAacOnly(track)!!.level).isEqualTo(level)
        }
    }

    /** A server that ignores aac=only answers FLAC: that saves no data, so the chain goes on to Qobuz. */
    @Test
    fun `prefer-AAC refuses a FLAC answer`() = runTest {
        coEvery { client.lookup(any(), allowAac = true, cacheOnly = false, aacOnly = true) } returns TidalLookup.Found(stream("flac"))
        assertThat(TidalStreamResolver(client, prefs, quality).resolveAacOnly(track)).isNull()
    }

    @Test
    fun `prefer-AAC is a miss on busy, spent, no match and error`() = runTest {
        for (r in listOf(TidalLookup.Busy(1L), TidalLookup.Spent(1L), TidalLookup.NoMatch, TidalLookup.Failed, TidalLookup.Off)) {
            coEvery { client.lookup(any(), allowAac = true, cacheOnly = false, aacOnly = true) } returns r
            assertThat(TidalStreamResolver(client, prefs, quality).resolveAacOnly(track)).isNull()
        }
    }

    @Test
    fun `prefer-AAC makes no request with no relay configured`() = runTest {
        coEvery { client.isConfigured() } returns false
        assertThat(TidalStreamResolver(client, prefs, quality).resolveAacOnly(track)).isNull()
        coVerify(exactly = 0) { client.lookup(any(), any(), any(), any()) }
    }
}
