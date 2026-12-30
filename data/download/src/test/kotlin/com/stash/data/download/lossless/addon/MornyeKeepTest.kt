package com.stash.data.download.lossless.addon

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.addons.contract.AddonKind
import com.stash.addons.contract.Manifest
import com.stash.addons.contract.SearchResponse
import com.stash.addons.contract.StreamCapabilities
import com.stash.addons.contract.StreamInfo
import com.stash.addons.contract.StreamRequest
import com.stash.addons.contract.Tier
import com.stash.addons.contract.Track
import com.stash.core.addons.AddonDialect
import com.stash.core.addons.AddonRegistry
import com.stash.core.addons.AddonResult
import com.stash.core.addons.HttpAddonClient
import com.stash.core.addons.InstalledAddon
import com.stash.core.addons.KeptSong
import com.stash.core.addons.MornyeTransport
import com.stash.core.addons.NoFirstPartyAddons
import com.stash.core.addons.OpenAddonRateGate
import com.stash.core.addons.UnsignedAddons
import com.stash.core.data.audio.FFmpegBridge
import com.stash.data.download.lossless.AggregatorRateLimiter
import com.stash.data.download.lossless.AudioFormat
import com.stash.data.download.lossless.DashFlacDownloader
import com.stash.data.download.lossless.LosslessQualityTier
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.lossless.LosslessUrlDownloader
import com.stash.data.download.lossless.MornyeKeep
import com.stash.data.download.lossless.SourceResult
import com.stash.data.download.lossless.TrackQuery
import com.stash.data.download.lossless.tidal.FakeAddonRefDao
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Keeping a song from a lossless Mornye extension: matched by search, made in the engine, moved into the library, never fetched. */
class MornyeKeepTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Registry(list: List<InstalledAddon>) : AddonRegistry {
        override val addons: StateFlow<List<InstalledAddon>> = MutableStateFlow(list)
    }

    private val prefs: LosslessSourcePreferences = mockk { coEvery { qualityTierNow() } returns LosslessQualityTier.HI_RES }

    private fun extension(tiers: List<String>, key: String = "qobuz") = InstalledAddon(
        base = "mornye://$key",
        manifest = Manifest(
            stash = 1, id = "mornye.$key", name = key, version = "1", kind = AddonKind.PHONE, resources = listOf("search", "stream"),
            stream = StreamCapabilities(cors = false, manifests = listOf("none"), tiers = tiers),
        ),
        userAdded = true,
        dialect = AddonDialect.MORNYE,
    )

    private val lossless = extension(listOf("lossless", "hires"))
    private val lossy = extension(listOf("high"), key = "jio")

    // ------------------------------------------------------------------------------------------ the source

    @Test fun `only a lossless extension is a download source`() {
        val sources = AddonDownloadSources(Registry(listOf(lossless, lossy)), mockk(), AggregatorRateLimiter(), prefs).sources()
        assertThat(sources.map { it.id }).containsExactly("addon:mornye.qobuz")
    }

    @Test fun `the song is matched by search, and the answer names the song to keep and no address to fetch`() = runTest {
        val client: HttpAddonClient = mockk {
            coEvery { search(any(), any(), any(), any(), any()) } returns AddonResult.Ok(
                SearchResponse(tracks = listOf(Track(id = "9", title = "Digital Love", artist = "Daft Punk", durationMs = 301_000L))),
            )
        }
        val source = AddonDownloadSources(Registry(listOf(lossless)), AddonRefs(client, FakeAddonRefDao()), AggregatorRateLimiter(), prefs).sources().single()
        val r = source.resolve(TrackQuery(artist = "Daft Punk", title = "Digital Love", durationMs = 301_000L))!!
        assertThat(r.mornyeKeep!!.remoteId).isEqualTo("9")
        // The quality range asked for is the download tier: hi-res down to lossless.
        assertThat(r.mornyeKeep!!.request.tier).isEqualTo(Tier.HIRES)
        assertThat(r.mornyeKeep!!.request.minTier).isEqualTo(Tier.LOSSLESS)
        // Matching never prepares the song for playing: the song is asked for only when the download runs.
        coVerify(exactly = 0) { client.stream(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { client.download(any(), any(), any(), any(), any()) }
    }

    // ------------------------------------------------------------------------------------------ the download

    private class Transport(val body: suspend (File, StreamRequest) -> KeptSong) : MornyeTransport {
        val keeps = CopyOnWriteArrayList<Pair<String, StreamRequest>>()
        override suspend fun search(addon: InstalledAddon, query: String, limit: Int) = SearchResponse(emptyList())
        override suspend fun stream(addon: InstalledAddon, id: String, request: StreamRequest): StreamInfo = error("not for a keep")
        override suspend fun keep(
            addon: InstalledAddon, id: String, request: StreamRequest, destination: File, limits: com.stash.core.addons.KeepLimits, onProgress: (Long, Long) -> Unit,
        ): KeptSong {
            keeps += id to request
            return body(destination, request)
        }
    }

    /** The start of a FLAC file: the marker, then a STREAMINFO block saying [rate], [bits] and [samples]. */
    private fun flac(rate: Int, bits: Int, samples: Long): ByteArray {
        val head = java.nio.ByteBuffer.allocate(42)
        head.put("fLaC".toByteArray()).put(byteArrayOf(0x80.toByte(), 0, 0, 34)).putShort(4096).putShort(4096).put(ByteArray(6))
        head.putLong((rate.toLong() shl 44) or (1L shl 41) or ((bits - 1).toLong() shl 36) or samples)
        return head.array()
    }

    /** The start of an MP4 file. */
    private val mp4 = byteArrayOf(0, 0, 0, 32) + "ftypM4A ".toByteArray() + ByteArray(20)

    /** Stands in for ffmpeg: writes [out] where it is told to (null: fails, having written something), and keeps what it was asked. */
    private class Ffmpeg : FFmpegBridge {
        val asked = CopyOnWriteArrayList<List<String>>()
        var out: ByteArray? = null
        override suspend fun runWithStderrCapture(args: List<String>): String {
            asked += args
            assertThat(File(args[args.indexOf("-i") + 1]).exists()).isTrue()
            File(args.last()).writeBytes(out ?: "half".toByteArray())
            if (out == null) throw java.io.IOException("ffmpeg exited with code 183")
            return ""
        }
    }

    private val ffmpeg = Ffmpeg()

    private val dao = FakeAddonRefDao()

    private fun downloaderFor(transport: Transport): LosslessUrlDownloader {
        val client = HttpAddonClient(OkHttpClient(), OpenAddonRateGate, NoFirstPartyAddons, UnsignedAddons, mornye = transport)
        return LosslessUrlDownloader(OkHttpClient(), DashFlacDownloader(ffmpeg), client, AddonRefs(client, dao))
    }

    private val song = TrackQuery(artist = "Daft Punk", title = "Digital Love")

    private fun keepSource() = SourceResult(
        sourceId = "addon:mornye.qobuz",
        downloadUrl = "mornye-keep:",
        format = AudioFormat(codec = "flac", bitrateKbps = 0, sampleRateHz = 0, bitsPerSample = 0, fileExtension = "flac"),
        confidence = 1f,
        maxBytes = 50_000_000L,
        mornyeKeep = MornyeKeep(lossless, "9", StreamRequest(Tier.HIRES, Tier.LOSSLESS), song),
    )

    private fun dest() = File(tmp.newFolder(), "lossless_1.flac")

    @Test fun `a kept song arrives where the library wants it, as a flac, with no URL fetched`() = runBlocking<Unit> {
        val transport = Transport { to, _ -> to.writeText("fLaC-song-bytes-of-a-song"); KeptSong(to, "flac") }
        val dest = dest()
        val result = downloaderFor(transport).download(keepSource(), dest)
        assertThat(result.isSuccess).isTrue()
        assertThat(dest.readText()).isEqualTo("fLaC-song-bytes-of-a-song")
        assertThat(transport.keeps.single().first).isEqualTo("9")
    }

    @Test fun `a file that is not the flac it was said to be is not kept`() = runBlocking<Unit> {
        val transport = Transport { to, _ -> to.writeText("ID3-not-flac"); KeptSong(to, "mp3") }
        val dest = dest()
        val result = downloaderFor(transport).download(keepSource(), dest)
        assertThat(result.exceptionOrNull()).isInstanceOf(LosslessUrlDownloader.NotTheStatedFormatException::class.java)
        assertThat(dest.exists()).isFalse()
    }

    @Test fun `a FLAC that came inside an MP4 is copied out into the FLAC file the library keeps`() = runBlocking<Unit> {
        ffmpeg.out = flac(44_100, 16, samples = 0) // Tidal's does not always say how many samples there are
        val transport = Transport { to, _ -> to.writeBytes(mp4); KeptSong(to, "flac", bitDepth = 16, sampleRate = 44_100, durationMs = 301_000) }
        val dest = dest()
        val source = keepSource()
        assertThat(downloaderFor(transport).download(source, dest).isSuccess).isTrue()
        assertThat(dest.readBytes()).isEqualTo(ffmpeg.out)
        // Copied, not packed again; and the MP4 it came in is gone.
        assertThat(ffmpeg.asked.single()).containsAtLeast("-c:a", "copy").inOrder()
        assertThat(dest.parentFile!!.list()!!.toList()).containsExactly(dest.name)
        assertThat(source.mornyeKeep!!.kept.get()!!.file).isEqualTo(dest)
    }

    @Test fun `an ALAC is made into a FLAC of the same rate and depth`() = runBlocking<Unit> {
        ffmpeg.out = flac(96_000, 24, samples = 301L * 96_000)
        val transport = Transport { to, _ -> to.writeBytes(mp4); KeptSong(to, "alac", bitDepth = 24, sampleRate = 96_000, durationMs = 301_000) }
        val dest = dest()
        assertThat(downloaderFor(transport).download(keepSource(), dest).isSuccess).isTrue()
        assertThat(dest.readBytes()).isEqualTo(ffmpeg.out)
        val args = ffmpeg.asked.single()
        assertThat(args).containsAtLeast("-c:a", "flac").inOrder()
        // A packet it cannot read stops it, and it is told nothing that would change the sound.
        assertThat(args).contains("-xerror")
        assertThat(args.intersect(setOf("-ar", "-sample_fmt", "-af", "-t"))).isEmpty()
    }

    @Test fun `a song that does not come out as it was is not kept`() = runBlocking<Unit> {
        val whole = 301L * 96_000
        val wrong = listOf<Pair<String, ByteArray?>>(
            "another rate" to flac(48_000, 24, whole / 2),
            "another depth" to flac(96_000, 16, whole),
            "an end missing" to flac(96_000, 24, whole / 2),
            "not a flac" to "OggS-something-else-altogether".toByteArray(),
            "ffmpeg failed" to null,
        )
        for ((what, out) in wrong) {
            ffmpeg.out = out
            val transport = Transport { to, _ -> to.writeBytes(mp4); KeptSong(to, "alac", bitDepth = 24, sampleRate = 96_000, durationMs = 301_000) }
            val dest = dest()
            val source = keepSource()
            val result = downloaderFor(transport).download(source, dest)
            assertWithMessage(what).that(result.exceptionOrNull()).isInstanceOf(LosslessUrlDownloader.MornyeKeepFailed::class.java)
            assertWithMessage(what).that(dest.parentFile!!.list()!!.toList()).isEmpty()
            assertWithMessage(what).that(source.mornyeKeep!!.kept.get()).isNull()
        }
        // Nothing was said of the song: it may be asked for again.
        assertThat(dao.rows).isEmpty()
    }

    @Test fun `a plain FLAC is left as it came, with no ffmpeg`() = runBlocking<Unit> {
        val transport = Transport { to, _ -> to.writeBytes(flac(44_100, 16, 1)); KeptSong(to, "flac", bitDepth = 16, sampleRate = 44_100) }
        assertThat(downloaderFor(transport).download(keepSource(), dest()).isSuccess).isTrue()
        assertThat(ffmpeg.asked).isEmpty()
    }

    @Test fun `a keep that fails is a failed download that leaves no file, so the next source is tried`() = runBlocking<Unit> {
        val transport = Transport { to, _ ->
            to.writeText("partial")
            throw IllegalStateException("gone")
        }
        val dest = dest()
        val result = downloaderFor(transport).download(keepSource(), dest)
        // The typed failure the download manager reads as "try the next source", not a wrong file and not a cooldown.
        assertThat(result.exceptionOrNull()).isInstanceOf(LosslessUrlDownloader.MornyeKeepFailed::class.java)
        assertThat(dest.exists()).isFalse()
        // An error that says nothing of the song leaves its match alone.
        assertThat(dao.rows).isEmpty()
    }

    @Test fun `an extension that cannot give the song loses its match and is stamped a lossless miss, so it is not asked again and again`() = runBlocking<Unit> {
        val key = com.stash.data.download.lossless.tidal.TidalClient.cacheKey(song)
        val rid = AddonRefs.rowId(lossless.id)
        dao.upsert(com.stash.core.data.db.entity.AddonRefEntity(rid, key, remoteId = "9", resolvedAt = 1L))
        val transport = Transport { _, _ -> throw com.stash.core.addons.MornyeKeepRefused("no lossless quality") }
        val result = downloaderFor(transport).download(keepSource(), dest())
        assertThat(result.exceptionOrNull()).isInstanceOf(LosslessUrlDownloader.MornyeKeepFailed::class.java)
        val row = dao.get(rid, key)!!
        assertThat(row.remoteId).isNull() // the match is dropped
        assertThat(row.losslessMissAt).isNotNull() // and the miss stamped
    }

    @Test fun `what the engine says the file is reaches the source result, for the library to record`() = runBlocking<Unit> {
        val transport = Transport { to, _ -> to.writeText("fLaC-song-bytes-of-a-song"); KeptSong(to, "flac", bitDepth = 24, sampleRate = 96_000, quality = "FLAC_24") }
        val source = keepSource()
        downloaderFor(transport).download(source, dest())
        val kept = source.mornyeKeep!!.kept.get()!!
        assertThat(kept.bitDepth).isEqualTo(24)
        assertThat(kept.sampleRate).isEqualTo(96_000)
    }

    @Test fun `a cancelled download cancels the keep, rethrows the cancellation and leaves no file`() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Boolean>()
        val transport = Transport { to, _ ->
            to.writeText("partial")
            started.complete(Unit)
            try {
                kotlinx.coroutines.awaitCancellation()
            } catch (e: CancellationException) {
                cancelled.complete(true)
                throw e
            }
        }
        val dest = dest()
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).async { downloaderFor(transport).download(keepSource(), dest) }
        started.await()
        job.cancelAndJoin()
        assertThat(cancelled.await()).isTrue()
        assertThat(job.isCancelled).isTrue()
        assertThat(dest.exists()).isFalse()
    }

    @Test fun `the quality range the source asked for reaches the engine unchanged`() = runBlocking<Unit> {
        val transport = Transport { to, _ -> to.writeText("fLaC"); KeptSong(to, "flac") }
        downloaderFor(transport).download(keepSource(), dest())
        assertThat(transport.keeps.single().second).isEqualTo(StreamRequest(Tier.HIRES, Tier.LOSSLESS))
    }
}
