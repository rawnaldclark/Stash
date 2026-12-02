package com.stash.data.download.lossless.addon

import com.google.common.truth.Truth.assertThat
import com.stash.addons.contract.AddonKind
import com.stash.addons.contract.Delivery
import com.stash.addons.contract.Manifest
import com.stash.addons.contract.SearchResponse
import com.stash.addons.contract.StreamCapabilities
import com.stash.addons.contract.StreamInfo
import com.stash.addons.contract.StreamRequest
import com.stash.addons.contract.Tier
import com.stash.addons.contract.Track
import com.stash.core.addons.AddonDialect
import com.stash.core.addons.AddonRateGate
import com.stash.core.addons.HttpAddonClient
import com.stash.core.addons.InstalledAddon
import com.stash.core.addons.MornyeTransport
import com.stash.core.addons.NoFirstPartyAddons
import com.stash.core.addons.SteppedAsideException
import com.stash.core.addons.UnsignedAddons
import com.stash.data.download.lossless.TrackQuery
import com.stash.data.download.lossless.tidal.FakeAddonRefDao
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Test

/**
 * A Mornye extension that has no time for a song steps aside: through [AddonRefs] and the real client, that says nothing
 * of the song (the ref stays, no miss is stamped) and nothing of the extension (the breaker hears nothing). A song
 * refused for its quality is no miss either.
 */
class MornyeSteppedAsideRefsTest {
    private class Gate : AddonRateGate {
        val told = CopyOnWriteArrayList<String>()
        override suspend fun admit(key: String, paced: Boolean) = true
        override suspend fun onAnswer(key: String) { told += "answer" }
        override suspend fun onRateLimited(key: String, retryAfterMs: Long?) { told += "limited" }
        override suspend fun onFailure(key: String) { told += "failure" }
    }

    private class Transport : MornyeTransport {
        var streamBehaviour: () -> StreamInfo = { throw SteppedAsideException() }
        var streams = 0
        override suspend fun search(addon: InstalledAddon, query: String, limit: Int) = SearchResponse(
            tracks = listOf(Track(id = "9", title = "Digital Love", artist = "Daft Punk", durationMs = 301_000L)),
        )
        override suspend fun stream(addon: InstalledAddon, id: String, request: StreamRequest): StreamInfo {
            streams++
            return streamBehaviour()
        }
        override suspend fun keep(
            addon: InstalledAddon, id: String, request: StreamRequest, destination: java.io.File, limits: com.stash.core.addons.KeepLimits, onProgress: (Long, Long) -> Unit,
        ): com.stash.core.addons.KeptSong = error("not a keep")
    }

    private val gate = Gate()
    private val transport = Transport()
    private val client = HttpAddonClient(OkHttpClient(), gate, NoFirstPartyAddons, UnsignedAddons, mornye = transport)
    private val dao = FakeAddonRefDao()
    private val refs = AddonRefs(client, dao)

    private fun extension(tiers: List<String>) = InstalledAddon(
        base = "mornye://jio",
        manifest = Manifest(
            stash = 1, id = "mornye.jio", name = "Jio", version = "1", kind = AddonKind.PHONE, resources = listOf("search", "stream"),
            stream = StreamCapabilities(cors = false, manifests = listOf("none"), tiers = tiers),
        ),
        userAdded = true,
        dialect = AddonDialect.MORNYE,
    )

    private val song = TrackQuery(artist = "Daft Punk", title = "Digital Love", durationMs = 301_000L)

    @Test fun `no time left is neither a miss of the song nor a failure of the extension`() = runBlocking<Unit> {
        val addon = extension(listOf("high"))
        val first = refs.stream(addon, song, AddonRefs.Pass.LOSSY, StreamRequest(Tier.HIGH, Tier.HIGH))
        assertThat(first).isEqualTo(AddonRefs.Streamed.Unavailable)
        val row = dao.rows.values.single()
        // The ref made by the search is kept, and nothing is stamped for either pass.
        assertThat(row.remoteId).isEqualTo("9")
        assertThat(row.losslessMissAt).isNull()
        assertThat(row.aacMissAt).isNull()
        assertThat(gate.told).doesNotContain("failure")

        // The next play is asked again, not answered with a 14-day miss.
        transport.streamBehaviour = { StreamInfo(url = "stash-mornye://play/h", manifest = Delivery.NONE, tier = Tier.HIGH, cors = false) }
        val second = refs.stream(addon, song, AddonRefs.Pass.LOSSY, StreamRequest(Tier.HIGH, Tier.HIGH))
        assertThat(second).isInstanceOf(AddonRefs.Streamed.Ok::class.java)
        assertThat(transport.streams).isEqualTo(2)
    }

    @Test fun `a hi-res-only extension refused for a CD play is no miss either, and nothing is downloaded`() = runBlocking<Unit> {
        // Declares hi-res only; a CD request (lossless exactly) cannot reach it: refused up front, with no stamp.
        val addon = extension(listOf("hires"))
        val result = refs.stream(addon, song, AddonRefs.Pass.LOSSLESS, StreamRequest(Tier.LOSSLESS, Tier.LOSSLESS))
        assertThat(result).isEqualTo(AddonRefs.Streamed.Miss)
        val row = dao.rows.values.single()
        assertThat(row.remoteId).isEqualTo("9")
        assertThat(row.losslessMissAt).isNull()
        assertThat(transport.streams).isEqualTo(0)
    }
}
