package com.stash.core.addons

import com.google.common.truth.Truth.assertThat
import com.stash.addons.contract.Delivery
import com.stash.addons.contract.Descriptor
import com.stash.addons.contract.ErrorCode
import com.stash.addons.contract.ResolveQuery
import com.stash.addons.contract.SearchResponse
import com.stash.addons.contract.StreamInfo
import com.stash.addons.contract.StreamRequest
import com.stash.addons.contract.Tier
import com.stash.addons.contract.Track
import com.stash.core.mornye.MornyeAccess
import com.stash.core.mornye.MornyeException
import com.stash.core.mornye.MornyeExtension
import com.stash.core.mornye.MornyeTrouble
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import okhttp3.OkHttpClient
import org.junit.Test

/** [HttpAddonClient]'s way into a Mornye extension: in this process, through a [MornyeTransport], with the circuit as ever. */
class MornyeClientTest {
    /** A circuit that remembers what it was told. */
    private class Gate : AddonRateGate {
        val told = CopyOnWriteArrayList<String>()
        var open = true
        override suspend fun admit(key: String, paced: Boolean) = open
        override suspend fun onAnswer(key: String) { told += "answer" }
        override suspend fun onRateLimited(key: String, retryAfterMs: Long?) { told += "limited:$retryAfterMs" }
        override suspend fun onFailure(key: String) { told += "failure" }
    }

    private class Transport : MornyeTransport {
        val searches = CopyOnWriteArrayList<String>()
        val streams = CopyOnWriteArrayList<String>()
        var next: () -> Any = { error("unset") }

        @Suppress("UNCHECKED_CAST")
        override suspend fun search(addon: InstalledAddon, query: String, limit: Int): SearchResponse {
            searches += query
            return next() as SearchResponse
        }

        override suspend fun stream(addon: InstalledAddon, id: String, request: StreamRequest): StreamInfo {
            streams += id
            return next() as StreamInfo
        }

        val keeps = CopyOnWriteArrayList<String>()

        override suspend fun keep(
            addon: InstalledAddon, id: String, request: StreamRequest, destination: java.io.File, limits: KeepLimits, onProgress: (Long, Long) -> Unit,
        ): KeptSong {
            keeps += id
            return next() as KeptSong
        }
    }

    private val gate = Gate()
    private val transport = Transport()
    private val client = HttpAddonClient(OkHttpClient(), gate, NoFirstPartyAddons, UnsignedAddons, mornye = transport)

    private fun addon(qualities: String = "[]") = MornyeAddons.toAddon(
        MornyeExtension(
            key = "jio", name = "jio", displayName = "JioSaavn", version = "1", description = "", enabled = true, playable = true,
            methods = emptyList(), repository = null, installedAt = 0, settings = JsonNull,
            qualityOptions = kotlinx.serialization.json.Json.parseToJsonElement(qualities), globalActions = JsonNull,
            access = MornyeAccess("none", true, emptyList(), true),
        ),
        emptySet(),
    )!!

    private fun info(tier: Tier) = StreamInfo(url = "stash-mornye://play/h", manifest = Delivery.NONE, tier = tier, cors = false)

    private fun failed(r: AddonResult<*>): AddonFailure = (r as AddonResult.Failed).failure

    @Test fun `a search goes to the engine and its rows come back as tracks`() = runBlocking<Unit> {
        transport.next = { SearchResponse(listOf(Track("t1", "Kesariya", "Arijit"))) }
        val result = client.search(addon(), "Arijit Kesariya", limit = 5)
        assertThat((result as AddonResult.Ok).value.tracks.single().title).isEqualTo("Kesariya")
        assertThat(transport.searches).containsExactly("Arijit Kesariya")
        assertThat(gate.told).containsExactly("answer")
    }

    @Test fun `a song is matched by search only, so resolve is not offered`() = runBlocking<Unit> {
        val result = client.resolve(addon(), ResolveQuery(Descriptor("Kesariya", "Arijit")))
        assertThat(failed(result)).isEqualTo(AddonFailure.NotOffered)
        assertThat(transport.searches).isEmpty()
    }

    @Test fun `a stream in the asked range is answered, and the circuit hears it`() = runBlocking<Unit> {
        transport.next = { info(Tier.HIGH) }
        val result = client.stream(addon(), "t1", StreamRequest(Tier.HIGH, Tier.HIGH))
        assertThat((result as AddonResult.Ok).value.url).isEqualTo("stash-mornye://play/h")
        assertThat(transport.streams).containsExactly("t1")
        assertThat(gate.told).containsExactly("answer")
    }

    @Test fun `a stream outside the range is a quality miss that holds the answer for a lower range`() = runBlocking<Unit> {
        transport.next = { info(Tier.HIGH) }
        val refused = failed(client.stream(addon(), "t1", StreamRequest(Tier.LOW, Tier.LOW))) as AddonFailure.Refused
        // Asked for LOW only, an extension that declares HIGH is not even asked: no download for nothing.
        assertThat(refused.code).isEqualTo(ErrorCode.QUALITY_UNAVAILABLE)
        assertThat(refused.held).isNull()
        assertThat(transport.streams).isEmpty()

        // A lossless extension asked for CD, answering hi-res: the song was made ready, so the answer is held.
        transport.next = { info(Tier.HIRES) }
        val lossless = addon("""[{"id":"LOSSLESS","kind":"lossless"}]""")
        val held = failed(client.stream(lossless, "t1", StreamRequest(Tier.LOSSLESS, Tier.LOSSLESS))) as AddonFailure.Refused
        assertThat(held.code).isEqualTo(ErrorCode.QUALITY_UNAVAILABLE)
        assertThat(held.held).isNotNull()
        assertThat(transport.streams).containsExactly("t1")
    }

    @Test fun `a song that is still coming in is no failure of the extension, and nothing is stamped for it`() = runBlocking<Unit> {
        transport.next = { throw com.stash.core.mornye.MornyeNotReadyYet() }
        val failure = failed(client.stream(addon(), "t1", StreamRequest(Tier.HIGH, Tier.HIGH)))
        assertThat(failure).isEqualTo(AddonFailure.NotReadyYet)
        assertThat(failure.isMiss).isFalse()
        assertThat(failure.isOutage).isFalse()
        assertThat(gate.told).isEmpty()
    }

    @Test fun `a lossless song is kept through the engine, and the circuit hears it`() = runBlocking<Unit> {
        val file = java.io.File("kept.flac")
        transport.next = { KeptSong(file, "flac") }
        val lossless = addon("""[{"id":"FLAC_16","kind":"lossless"}]""")
        val result = client.keepMornye(lossless, "t1", StreamRequest(Tier.HIRES, Tier.LOSSLESS), file)
        assertThat((result as AddonResult.Ok).value.file).isEqualTo(file)
        assertThat(transport.keeps).containsExactly("t1")
        assertThat(gate.told).containsExactly("answer")
    }

    @Test fun `a lossy extension is never asked to keep a lossless song, and nothing is downloaded`() = runBlocking<Unit> {
        val refused = failed(client.keepMornye(addon(), "t1", StreamRequest(Tier.HIRES, Tier.LOSSLESS), java.io.File("x.flac"))) as AddonFailure.Refused
        assertThat(refused.code).isEqualTo(ErrorCode.QUALITY_UNAVAILABLE)
        assertThat(transport.keeps).isEmpty()
    }

    @Test fun `a cancelled keep is no failure of the extension`() = runBlocking<Unit> {
        val lossless = addon("""[{"id":"FLAC_16","kind":"lossless"}]""")
        gate.told.clear()
        transport.next = { throw kotlinx.coroutines.CancellationException("stop") }
        val outcome = runCatching { client.keepMornye(lossless, "t1", StreamRequest(Tier.HIRES, Tier.LOSSLESS), java.io.File("x.flac")) }
        assertThat(outcome.exceptionOrNull()).isInstanceOf(kotlinx.coroutines.CancellationException::class.java)
        assertThat(gate.told).isEmpty()
    }

    private fun keepOutcome(throwing: Throwable): Pair<AddonResult<KeptSong>, List<String>> = runBlocking {
        gate.told.clear()
        transport.next = { throw throwing }
        val lossless = addon("""[{"id":"FLAC_16","kind":"lossless"}]""")
        client.keepMornye(lossless, "t1", StreamRequest(Tier.HIRES, Tier.LOSSLESS), java.io.File("x.flac")) to gate.told.toList()
    }

    @Test fun `only the extension's own faults reach its circuit when a keep fails`() {
        val mornyeFailed = com.stash.core.mornye.MornyeTrouble.Failed("x")
        // Ours: no report, no refusal of the song.
        val ours = listOf<Pair<Throwable, AddonFailure>>(
            java.io.IOException("disk full") to AddonFailure.Network,
            com.stash.core.mornye.MornyeKeepException(com.stash.core.mornye.MornyeKeepException.Kind.LOCAL) to AddonFailure.Network,
            com.stash.core.mornye.MornyeKeepException(com.stash.core.mornye.MornyeKeepException.Kind.TOO_SLOW) to AddonFailure.Timeout,
            com.stash.core.mornye.MornyeException(mornyeFailed) to AddonFailure.Network,
        )
        for ((local, expected) in ours) {
            val (result, told) = keepOutcome(local)
            assertThat(failed(result)).isEqualTo(expected)
            assertThat(told).isEmpty()
        }
        // No time left to wait for the play's slots steps aside: nothing reported either.
        val (late, lateTold) = keepOutcome(SteppedAsideException())
        assertThat(failed(late)).isEqualTo(AddonFailure.SteppedAside)
        assertThat(lateTold).isEmpty()
        // The extension's own: a rate limit, a page to verify, "cannot give it", a stall.
        assertThat(keepOutcome(com.stash.core.mornye.MornyeException(com.stash.core.mornye.MornyeTrouble.RateLimited(30, "slow down"))).second)
            .containsExactly("limited:30000")
        assertThat(keepOutcome(com.stash.core.mornye.MornyeException(com.stash.core.mornye.MornyeTrouble.Unavailable("gone"))).second)
            .containsExactly("answer")
        assertThat(keepOutcome(com.stash.core.mornye.MornyeKeepException(com.stash.core.mornye.MornyeKeepException.Kind.STALLED)).second)
            .containsExactly("failure")
        // A file that is not what was asked for is the song's refusal (quality_unavailable), an answer and not a fault.
        val (refused, told) = keepOutcome(MornyeKeepRefused("not a flac"))
        assertThat((failed(refused) as AddonFailure.Refused).code).isEqualTo(ErrorCode.QUALITY_UNAVAILABLE)
        assertThat(told).containsExactly("answer")
    }

    @Test fun `trouble reaches the circuit as it does for an add-on over HTTP`() = runBlocking<Unit> {
        fun ask(t: MornyeTrouble): AddonFailure {
            transport.next = { throw MornyeException(t) }
            return failed(runBlocking { client.search(addon(), "x") })
        }
        // It failed: a failure of the add-on, counted toward its breaker.
        assertThat((ask(MornyeTrouble.Failed("boom")) as AddonFailure.Refused).code).isEqualTo(ErrorCode.UNAVAILABLE)
        // It cannot give the song: an answer, not a failure.
        assertThat((ask(MornyeTrouble.Unavailable("gone")) as AddonFailure.Refused).code).isEqualTo(ErrorCode.NOT_FOUND)
        // Limited: paused for what it said.
        ask(MornyeTrouble.RateLimited(30, "slow"))
        assertThat(ask(MornyeTrouble.Missing("off"))).isEqualTo(AddonFailure.NotOffered)
        assertThat(gate.told).containsAtLeast("failure", "answer", "limited:30000").inOrder()
    }

    @Test fun `what else goes wrong inside is a network-style failure and says only what kind`() = runBlocking<Unit> {
        val logged = CopyOnWriteArrayList<String>()
        client.logHook = { logged += it }
        transport.next = { throw IllegalStateException("secret https://x.test/?token=abc") }
        assertThat(failed(client.search(addon(), "x"))).isEqualTo(AddonFailure.Network)
        assertThat(gate.told).containsExactly("failure")
        assertThat(logged.joinToString()).doesNotContain("secret")
    }

    @Test fun `a cancelled caller stays cancelled and the circuit hears nothing`() = runBlocking<Unit> {
        transport.next = { throw CancellationException("stop") }
        val outcome = runCatching { client.search(addon(), "x") }.exceptionOrNull()
        assertThat(outcome).isInstanceOf(CancellationException::class.java)
        assertThat(gate.told).isEmpty()
    }

    @Test fun `a paused add-on is not asked`() = runBlocking<Unit> {
        gate.open = false
        assertThat(failed(client.search(addon(), "x"))).isEqualTo(AddonFailure.Paused)
        assertThat(client.stream(addon(), "t1", StreamRequest(Tier.HIGH, Tier.HIGH)).let(::failed)).isEqualTo(AddonFailure.Paused)
        assertThat(transport.searches).isEmpty()
        assertThat(transport.streams).isEmpty()
    }

    @Test fun `keeping a song is not offered yet`() = runBlocking<Unit> {
        val result = client.download(addon(), "t1", StreamRequest(Tier.HIGH, Tier.HIGH))
        assertThat(failed(result)).isEqualTo(AddonFailure.NotOffered)
    }
}
