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
import com.stash.core.addons.HttpAddonClient
import com.stash.core.addons.InstalledAddon
import com.stash.core.addons.KeepLimits
import com.stash.core.addons.KeptSong
import com.stash.core.addons.MornyeTransport
import com.stash.core.addons.NoFirstPartyAddons
import com.stash.core.addons.OpenAddonRateGate
import com.stash.core.addons.SteppedAsideException
import com.stash.core.addons.UnsignedAddons
import com.stash.core.mornye.MornyeException
import com.stash.core.mornye.MornyeNotReadyYet
import com.stash.core.mornye.MornyeTrouble
import com.stash.data.download.lossless.LosslessBusyNote
import com.stash.data.download.lossless.TrackQuery
import com.stash.data.download.lossless.tidal.FakeAddonRefDao
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.junit.Test

/**
 * An extension whose search says no song's length (Amazon Music's): the likely rows are asked for one by one, and the song's
 * own length decides, as it does for any row that states one.
 */
class MornyeDetailsTest {
    private class Transport : MornyeTransport {
        var rows = emptyList<Track>()

        /** What the extension says of one song; none for an id that is not here. */
        var details = mapOf<String, Track>()
        var failing: Exception? = null
        var streaming: () -> StreamInfo = { StreamInfo(url = "stash-mornye://play/h", manifest = Delivery.NONE, tier = Tier.LOSSLESS, cors = false) }
        val asked = CopyOnWriteArrayList<String>()
        val limits = CopyOnWriteArrayList<Long>()
        val streamed = CopyOnWriteArrayList<String>()

        override suspend fun search(addon: InstalledAddon, query: String, limit: Int) = SearchResponse(tracks = rows)
        override suspend fun details(addon: InstalledAddon, id: String, limitMs: Long): Track? {
            asked += id
            limits += limitMs
            failing?.let { throw it }
            return details[id]
        }

        override suspend fun stream(addon: InstalledAddon, id: String, request: StreamRequest): StreamInfo {
            streamed += id
            return streaming()
        }

        override suspend fun keep(
            addon: InstalledAddon, id: String, request: StreamRequest, destination: File, limits: KeepLimits, onProgress: (Long, Long) -> Unit,
        ): KeptSong = error("not a keep")
    }

    private val transport = Transport()
    private val client = HttpAddonClient(OkHttpClient(), OpenAddonRateGate, NoFirstPartyAddons, UnsignedAddons, mornye = transport)
    private val dao = FakeAddonRefDao()
    private val refs = AddonRefs(client, dao)

    private val amazon = InstalledAddon(
        base = "mornye://amazon",
        manifest = Manifest(
            stash = 1, id = "mornye.amazon", name = "Amazon Music", version = "1", kind = AddonKind.PHONE, resources = listOf("search", "stream"),
            stream = StreamCapabilities(cors = false, manifests = listOf("none"), tiers = listOf("lossless")),
        ),
        userAdded = true,
        dialect = AddonDialect.MORNYE,
    )

    private val yellow = TrackQuery(artist = "Coldplay", title = "Yellow", album = "Parachutes", durationMs = 266_000L)

    private fun row(id: String, title: String = "Yellow", artist: String = "Coldplay") = Track(id = id, title = title, artist = artist)
    private fun said(id: String, ms: Long?, title: String = "Yellow", isrc: String? = null) =
        Track(id = id, title = title, artist = "Coldplay", durationMs = ms, isrc = isrc)

    private suspend fun find(query: TrackQuery = yellow, paced: Boolean = false) = refs.find(amazon, query, AddonRefs.Pass.LOSSLESS, paced = paced)

    @Test fun `the song whose own length fits is the match, under the id the search gave`() = runBlocking<Unit> {
        transport.rows = listOf(row("other", title = "Clocks"), row("take"), row("album"), row("never-asked"))
        // The first is another take of it, by its length; the second is the song, though its page names another country's twin.
        transport.details = mapOf("take" to said("take", 341_000), "album" to said("twin-of-album", 267_000, isrc = "GBAYE0000267"))
        val hit = find() as AddonRefs.Found.Hit
        assertThat(hit.ref.remoteId).isEqualTo("album")
        assertThat(hit.ref.durationMs).isEqualTo(267_000)
        assertThat(hit.ref.isrc).isEqualTo("GBAYE0000267")
        // Only songs with the right words are asked for, and none once the song is found.
        assertThat(transport.asked).containsExactly("take", "album").inOrder()
        assertThat(transport.limits.first()).isAtMost(AddonRefs.DETAILS_MS)
        // Found once, it is kept like any match: neither the search nor the details are asked again.
        assertThat((find() as AddonRefs.Found.Hit).ref.remoteId).isEqualTo("album")
        assertThat(transport.asked).hasSize(2)
    }

    @Test fun `songs with the right words and the wrong length are no match, and that is remembered`() = runBlocking<Unit> {
        transport.rows = listOf(row("a"), row("b"), row("c"), row("d"))
        transport.details = mapOf("a" to said("a", 30_000), "b" to said("b", 720_000), "c" to said("c", 31_000))
        assertThat(find()).isEqualTo(AddonRefs.Found.Miss)
        assertThat(transport.asked).containsExactly("a", "b", "c").inOrder() // three at most
        assertThat(find()).isEqualTo(AddonRefs.Found.Miss)
        assertThat(transport.asked).hasSize(3)
    }

    @Test fun `another version of the song is not taken for it, even at its length`() = runBlocking<Unit> {
        transport.rows = listOf(row("x"))
        // The search's row does not say so; the song's own details do.
        transport.details = mapOf("x" to said("x", 266_000, title = "Clocks"))
        assertThat(find()).isEqualTo(AddonRefs.Found.Miss)
    }

    @Test fun `with no answer nothing is known, so nothing is remembered`() = runBlocking<Unit> {
        transport.rows = listOf(row("a"), row("b"))
        for (trouble in listOf(MornyeException(MornyeTrouble.Failed("its page did not open")), SteppedAsideException())) {
            transport.failing = trouble
            transport.asked.clear()
            assertThat(find()).isEqualTo(AddonRefs.Found.Unavailable)
            // One that fails is not asked about the next: it would fail too, and the play waits.
            assertThat(transport.asked).containsExactly("a")
        }
        assertThat(dao.rows).isEmpty()
        transport.failing = null
        transport.details = mapOf("a" to said("a", 266_000))
        assertThat(find()).isInstanceOf(AddonRefs.Found.Hit::class.java)
    }

    @Test fun `an extension that says no length even then is no match, and is left alone for an hour`() = runBlocking<Unit> {
        var now = 1_000_000L
        refs.nowMs = { now }
        transport.rows = listOf(row("a"), row("b"))
        transport.details = mapOf("a" to said("a", null)) // and nothing at all of b
        assertThat(find()).isEqualTo(AddonRefs.Found.Unavailable)
        assertThat(find()).isEqualTo(AddonRefs.Found.Unavailable)
        assertThat(transport.asked).containsExactly("a", "b").inOrder()
        assertThat(dao.rows).isEmpty()
        now += 61 * 60_000L
        transport.details = mapOf("a" to said("a", 266_000))
        assertThat(find()).isInstanceOf(AddonRefs.Found.Hit::class.java)
    }

    @Test fun `rows that say their length are matched as before, with nothing more asked`() = runBlocking<Unit> {
        transport.rows = listOf(said("full", 266_000), row("bare"))
        assertThat((find() as AddonRefs.Found.Hit).ref.remoteId).isEqualTo("full")
        assertThat(transport.asked).isEmpty()
    }

    @Test fun `a download, which nobody waits for, gives the extension longer`() = runBlocking<Unit> {
        transport.rows = listOf(row("a"))
        transport.details = mapOf("a" to said("a", 266_000))
        find(paced = true)
        assertThat(transport.limits.single()).isGreaterThan(AddonRefs.DETAILS_MS)
    }

    @Test fun `a song still coming in is busy, not missing, so a look-ahead asks again and nothing is remembered`() = runBlocking<Unit> {
        transport.rows = listOf(said("9", 266_000))
        transport.streaming = { throw MornyeNotReadyYet() }
        val note = LosslessBusyNote()
        val before = System.currentTimeMillis()
        val answer = withContext(note) { refs.stream(amazon, yellow, AddonRefs.Pass.LOSSLESS, StreamRequest(Tier.HIRES, Tier.LOSSLESS)) }
        assertThat(answer).isEqualTo(AddonRefs.Streamed.Unavailable)
        assertThat(note.heard).isTrue()
        assertThat(note.untilMs - before).isAtLeast(AddonRefs.NOT_READY_AGAIN_MS)
        val kept = dao.rows.values.single()
        assertThat(kept.remoteId).isEqualTo("9")
        assertThat(kept.losslessMissAt).isNull()
    }

    private suspend fun noteOf(pass: AddonRefs.Pass, request: StreamRequest): LosslessBusyNote =
        LosslessBusyNote().also { note -> withContext(note) { refs.stream(amazon, yellow, pass, request) } }

    @Test fun `an extension that gives no answer about a song leaves what plays instead for that play only`() = runBlocking<Unit> {
        val lossless = StreamRequest(Tier.HIRES, Tier.LOSSLESS)
        transport.rows = listOf(said("9", 266_000))
        transport.streaming = { throw MornyeException(MornyeTrouble.Failed("the song took too long to download")) }
        // Failed, and after a few of those paused: asked for nothing, and still no answer about the song.
        repeat(8) {
            val note = noteOf(AddonRefs.Pass.LOSSLESS, lossless)
            assertThat(note.heard).isTrue()
            // Longer than a song: what plays now is not swapped for another wait in the middle of it.
            assertThat(note.untilMs - System.currentTimeMillis()).isGreaterThan(5 * 60_000L)
        }
        assertThat(noteOf(AddonRefs.Pass.LOSSY, StreamRequest(Tier.HIGH, Tier.HIGH)).heard).isFalse()
    }

    @Test fun `an extension that does not have the song leaves what plays instead as it is`() = runBlocking<Unit> {
        transport.rows = emptyList()
        assertThat(noteOf(AddonRefs.Pass.LOSSLESS, StreamRequest(Tier.HIRES, Tier.LOSSLESS)).heard).isFalse()

        transport.rows = listOf(said("9", 266_000))
        transport.streaming = { throw MornyeException(MornyeTrouble.Unavailable("not here")) }
        assertThat(noteOf(AddonRefs.Pass.LOSSLESS, StreamRequest(Tier.HIRES, Tier.LOSSLESS)).heard).isFalse()
    }
}
