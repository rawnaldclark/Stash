package com.stash.data.download.lossless

import com.google.common.truth.Truth.assertThat
import com.stash.data.download.lossless.qbdlx.QbdlxCredentialStore
import com.stash.data.download.lossless.relay.LosslessConfigFetcher
import com.stash.data.download.lossless.relay.TidalRelay
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Tests that need a source guaranteed to be consulted (not parked) use a
 * synthetic id (`"lucida"`) — the registry only special-cases the known parked
 * ids, so an unrecognised id always survives the filter.
 */
class LosslessSourceRegistryTest {

    private val prefs: LosslessSourcePreferences = mockk()
    private val healthGate: LosslessSourceHealthGate = mockk()
    private val streamingPreference: com.stash.core.data.prefs.StreamingPreference =
        mockk {
            // Normal use: all force-only toggles off so the full chain is consulted.
            coEvery { isForceQbdlxOnly() } returns false
            coEvery { isSkipQobuz() } returns false
        }

    // What the user has of their own; nothing by default.
    private val ownQobuzLogin = MutableStateFlow(false)
    private val ownTidalServer = MutableStateFlow<String?>(null)

    /** The download quality setting; Hi-Res unless a test picks another. */
    private var downloadTier = LosslessQualityTier.HI_RES

    init {
        every { prefs.bitchordEndpoint } returns ownTidalServer
        coEvery { prefs.qualityTierNow() } answers { downloadTier }
    }

    /** The real rule ([LosslessAvailability.ownTidalFirst]), read from the flows above. */
    private val availability = LosslessAvailability(
        credentialStore = mockk<QbdlxCredentialStore> {
            every { hasLogin } returns ownQobuzLogin
            every { connectedEmailFlow } returns MutableStateFlow(null)
        },
        config = mockk<LosslessConfigFetcher> {
            every { tidalRelay } returns MutableStateFlow<TidalRelay?>(TidalRelay("https://tidal.stash.example", null))
        },
        own = com.stash.data.download.lossless.tidal.OwnTidalServer(com.stash.core.addons.NoUserAddons, prefs),
    )

    private val query = TrackQuery(artist = "A", title = "B")

    /**
     * Phase 1's add-on download sources: an empty registry, and a client and limiter that fail the
     * test if anything asks them (strict mocks). Every test below therefore also proves the add-on
     * seam is inert.
     */
    private val noAddons = com.stash.data.download.lossless.addon.AddonDownloadSources(
        registry = object : com.stash.core.addons.AddonRegistry {
            override val addons = MutableStateFlow(emptyList<com.stash.core.addons.InstalledAddon>())
        },
        refs = mockk(),
        limiter = mockk(),
        prefs = prefs,
    )

    /** The saved play order; null (nothing was ever dragged) is the automatic one. */
    private val savedOrder = MutableStateFlow<List<String>?>(null)

    /** The play order over [savedOrder]. No add-on is on in the registry: an add-on's source below is named by its id alone. */
    private val playOrder = PlayOrder(
        savedOrder,
        { savedOrder.value = it },
        object : com.stash.core.addons.AddonRegistry {
            override val addons = MutableStateFlow(emptyList<com.stash.core.addons.InstalledAddon>())
        },
    )

    private fun registry(sources: Set<LosslessSource>) =
        LosslessSourceRegistry(sources, prefs, healthGate, streamingPreference, availability, noAddons, playOrder)

    private fun flacResult(srcId: String) = SourceResult(
        sourceId = srcId,
        downloadUrl = "https://cdn/$srcId.flac",
        downloadHeaders = emptyMap(),
        format = AudioFormat(codec = "flac", bitrateKbps = 0, sampleRateHz = 44_100, bitsPerSample = 16),
        confidence = 0.9f,
        sourceTrackId = "1",
        coverArtUrl = null,
    )

    private fun fakeSource(srcId: String, result: SourceResult?): LosslessSource =
        mockk {
            every { id } returns srcId
            coEvery { isEnabled() } returns true
            coEvery { resolve(any()) } returns result
            coEvery { rateLimitState() } returns RateLimitState(3.0, 0L, false, 0L, 0)
        }

    private fun acceptAnyQuality() {
        coEvery { prefs.minQualityNow() } returns LosslessSourcePreferences.MinQuality.ANY
    }

    @Test
    fun `a switched-off Tidal is not in the download chain - never asked, and never named in the chain line`() = runTest {
        // The chain line is what a diagnostics bundle carries: it must name what was really in play.
        acceptAnyQuality()
        coEvery { healthGate.isDegraded(any()) } returns false
        val qobuz = fakeSource("qbdlx_qobuz", null)
        val tidal = fakeSource("tidal_bitchord", flacResult("tidal_bitchord"))
        val off = MutableStateFlow(emptySet<String>())
        val order = PlayOrder(
            savedOrder,
            { savedOrder.value = it },
            object : com.stash.core.addons.AddonRegistry {
                override val addons = MutableStateFlow(emptyList<com.stash.core.addons.InstalledAddon>())
            },
            off,
        )
        val lines = mutableListOf<String>()
        val registry = LosslessSourceRegistry(linkedSetOf(qobuz, tidal), prefs, healthGate, streamingPreference, availability, noAddons, order)
            .also { it.chainLog = { line -> lines += line } }

        assertThat(registry.resolve(query)?.sourceId).isEqualTo("tidal_bitchord")
        assertThat(lines.last()).isEqualTo("chain [qbdlx_qobuz,tidal_bitchord]")

        off.value = setOf(PlayOrder.TIDAL)
        assertThat(registry.resolve(query)).isNull()
        assertThat(lines.last()).isEqualTo("chain [qbdlx_qobuz]")
        coVerify(exactly = 1) { tidal.resolve(any()) }
        // The screen that lists every source still has it.
        assertThat(registry.orderedSources().map { it.id }).containsExactly("qbdlx_qobuz", "tidal_bitchord").inOrder()

        off.value = emptySet()
        assertThat(registry.resolve(query)?.sourceId).isEqualTo("tidal_bitchord")
    }

    @Test
    fun `a source whose keep just failed is left out of the next attempt, and the next source is asked instead`() = runTest {
        acceptAnyQuality()
        coEvery { healthGate.isDegraded(any()) } returns false
        val first = fakeSource("lucida", flacResult("lucida"))
        val second = fakeSource("other_lossless", flacResult("other_lossless"))
        val registry = registry(linkedSetOf(first, second))

        // Nothing skipped: the first in the chain wins.
        assertThat(registry.resolve(query)?.sourceId).isEqualTo("lucida")
        // What the download set aside (its keep failed): never asked, and the second is.
        val skipped = kotlinx.coroutines.withContext(SkipLosslessSources(setOf("lucida"))) { registry.resolve(query) }
        assertThat(skipped?.sourceId).isEqualTo("other_lossless")
        coVerify(exactly = 1) { first.resolve(any()) }
        // Skipping is for that attempt only: the next resolve asks it again.
        assertThat(registry.resolve(query)?.sourceId).isEqualTo("lucida")
    }

    @Test
    fun `degraded source is skipped without resolving and the next source wins`() = runTest {
        acceptAnyQuality()
        // Use active (non-parked) sources so the normal chain reaches them.
        val lucidaResult = flacResult("lucida")
        val qbdlx = fakeSource("qbdlx_qobuz", flacResult("qbdlx_qobuz"))
        val lucida = fakeSource("lucida", lucidaResult)
        coEvery { healthGate.isDegraded("qbdlx_qobuz") } returns true
        coEvery { healthGate.isDegraded("lucida") } returns false

        // Qobuz is the play order's first; a source it doesn't name goes after.
        val registry = registry(linkedSetOf(qbdlx, lucida))
        val result = registry.resolve(query)

        assertThat(result).isEqualTo(lucidaResult)
        coVerify(exactly = 0) { qbdlx.resolve(any()) } // skipped before resolving
        coVerify(exactly = 1) { lucida.resolve(any()) }
    }

    @Test
    fun `qbdlx is tried ahead of lower-priority sources in the normal chain`() = runTest {
        coEvery { prefs.minQualityNow() } returns LosslessSourcePreferences.MinQuality.ANY
        coEvery { healthGate.isDegraded(any()) } returns false

        val qbdlxResult = flacResult("qbdlx_qobuz")
        // Both would match; qbdlx must win because it's ranked first (fast,
        // no proxy) — the unranked source (appended last) is never consulted.
        val qbdlx = fakeSource("qbdlx_qobuz", qbdlxResult)
        val lucida = fakeSource("lucida", flacResult("lucida"))

        val registry = registry(linkedSetOf(lucida, qbdlx)) // scrambled on purpose
        val result = registry.resolve(query)

        assertThat(result).isEqualTo(qbdlxResult)
        coVerify(exactly = 1) { qbdlx.resolve(any()) }
        coVerify(exactly = 0) { lucida.resolve(any()) }
    }

    @Test
    fun `no source resolves when all are degraded`() = runTest {
        acceptAnyQuality()
        val qbdlx = fakeSource("qbdlx_qobuz", flacResult("qbdlx_qobuz"))
        val tidal = fakeSource("tidal_bitchord", flacResult("tidal_bitchord"))
        coEvery { healthGate.isDegraded(any()) } returns true

        val registry = registry(linkedSetOf(qbdlx, tidal))

        assertThat(registry.resolve(query)).isNull()
        coVerify(exactly = 0) { qbdlx.resolve(any()) }
        coVerify(exactly = 0) { tidal.resolve(any()) }
    }

    @Test
    fun `the play order, not registration order, drives ranking`() = runTest {

        // Register sources out of order; one the play order doesn't name goes last.
        val lucida = fakeSource("lucida", flacResult("lucida"))
        val qbdlx = fakeSource("qbdlx_qobuz", flacResult("qbdlx_qobuz"))
        val tidal = fakeSource("tidal_bitchord", flacResult("tidal_bitchord"))

        val registry = registry(linkedSetOf(lucida, tidal, qbdlx))

        assertThat(registry.orderedSources().map { it.id })
            .containsExactly("qbdlx_qobuz", "tidal_bitchord", "lucida").inOrder()
    }

    // -- canSearchNow: can an empty answer be trusted as "no lossless version"? --

    private fun sourceInState(
        srcId: String,
        enabled: Boolean = true,
        circuitBroken: Boolean = false,
        recentFailures: Int = 0,
    ): LosslessSource = mockk {
        every { id } returns srcId
        coEvery { isEnabled() } returns enabled
        coEvery { rateLimitState() } returns RateLimitState(3.0, 0L, circuitBroken, 0L, recentFailures)
    }

    @Test
    fun `a healthy source in the chain means a lookup could really search`() = runTest {
        acceptAnyQuality()
        coEvery { healthGate.isDegraded(any()) } returns false

        assertThat(registry(linkedSetOf(sourceInState("lucida"))).canSearchNow()).isTrue()
    }

    @Test
    fun `no lookup could search while every source is off, degraded, broken or failing`() = runTest {
        acceptAnyQuality()
        coEvery { healthGate.isDegraded(any()) } returns false
        coEvery { healthGate.isDegraded("degraded") } returns true
        val sources = linkedSetOf(
            sourceInState("off", enabled = false),
            sourceInState("degraded"),
            sourceInState("broken", circuitBroken = true),
            // Its last call failed (a network error answers null like a miss does).
            sourceInState("failing", recentFailures = 1),
        )

        assertThat(registry(sources).canSearchNow()).isFalse()
    }

    @Test
    fun `a cancelled caller is rethrown, not treated as a failing source`() = runTest {
        acceptAnyQuality()
        coEvery { healthGate.isDegraded(any()) } returns false
        val cancelled = mockk<LosslessSource> {
            every { id } returns "lucida"
            coEvery { isEnabled() } returns true
            coEvery { resolve(any(), any()) } throws kotlinx.coroutines.CancellationException("worker stopped")
        }
        val next = fakeSource("other", flacResult("other"))

        val thrown = runCatching { registry(linkedSetOf(cancelled, next)).resolve(query) }.exceptionOrNull()

        assertThat(thrown).isInstanceOf(kotlinx.coroutines.CancellationException::class.java)
        coVerify(exactly = 0) { next.resolve(any(), any()) } // the chain stops; no lossy fallthrough
    }

    @Test
    fun `debug skip-Qobuz sends a download to Tidal and never asks Qobuz`() = runTest {
        coEvery { prefs.minQualityNow() } returns LosslessSourcePreferences.MinQuality.ANY
        coEvery { healthGate.isDegraded(any()) } returns false
        coEvery { streamingPreference.isSkipQobuz() } returns true

        val tidalResult = flacResult("tidal_bitchord")
        val qbdlx = fakeSource("qbdlx_qobuz", flacResult("qbdlx_qobuz"))
        val tidal = fakeSource("tidal_bitchord", tidalResult)

        val result = registry(linkedSetOf(qbdlx, tidal)).resolve(query)

        assertThat(result).isEqualTo(tidalResult)
        coVerify(exactly = 0) { qbdlx.resolve(any()) }
        coVerify(exactly = 1) { tidal.resolve(any()) }
    }

    @Test
    fun `skip-Qobuz off keeps Qobuz ahead of Tidal for downloads`() = runTest {
        coEvery { prefs.minQualityNow() } returns LosslessSourcePreferences.MinQuality.ANY
        coEvery { healthGate.isDegraded(any()) } returns false

        val qbdlxResult = flacResult("qbdlx_qobuz")
        val qbdlx = fakeSource("qbdlx_qobuz", qbdlxResult)
        val tidal = fakeSource("tidal_bitchord", flacResult("tidal_bitchord"))

        val result = registry(linkedSetOf(tidal, qbdlx)).resolve(query)

        assertThat(result).isEqualTo(qbdlxResult)
        coVerify(exactly = 0) { tidal.resolve(any()) }
    }

    // -- The user's own Tidal server ([LosslessAvailability.ownTidalFirst]) --

    private fun defaultOrderAnyQuality() {
        coEvery { prefs.minQualityNow() } returns LosslessSourcePreferences.MinQuality.ANY
        coEvery { healthGate.isDegraded(any()) } returns false
    }

    @Test
    fun `own Tidal server and no own Qobuz - Tidal is asked before Qobuz`() = runTest {
        defaultOrderAnyQuality()
        ownTidalServer.value = "https://tidal.mine.example"
        val tidalResult = flacResult("tidal_bitchord")
        val qbdlx = fakeSource("qbdlx_qobuz", flacResult("qbdlx_qobuz"))
        val tidal = fakeSource("tidal_bitchord", tidalResult)

        val result = registry(linkedSetOf(qbdlx, tidal)).resolve(query)

        assertThat(result).isEqualTo(tidalResult)
        coVerify(exactly = 0) { qbdlx.resolve(any()) }
    }

    @Test
    fun `own Tidal server first - a Tidal miss still falls back to Qobuz`() = runTest {
        defaultOrderAnyQuality()
        ownTidalServer.value = "https://tidal.mine.example"
        val qbdlxResult = flacResult("qbdlx_qobuz")
        val qbdlx = fakeSource("qbdlx_qobuz", qbdlxResult)
        val tidal = fakeSource("tidal_bitchord", null)

        val result = registry(linkedSetOf(qbdlx, tidal)).resolve(query)

        assertThat(result).isEqualTo(qbdlxResult)
        coVerifyOrder {
            tidal.resolve(any())
            qbdlx.resolve(any())
        }
    }

    @Test
    fun `own Tidal server and own Qobuz login - Qobuz keeps the lead`() = runTest {
        defaultOrderAnyQuality()
        ownTidalServer.value = "https://tidal.mine.example"
        ownQobuzLogin.value = true
        val qbdlxResult = flacResult("qbdlx_qobuz")
        val qbdlx = fakeSource("qbdlx_qobuz", qbdlxResult)
        val tidal = fakeSource("tidal_bitchord", flacResult("tidal_bitchord"))

        val result = registry(linkedSetOf(tidal, qbdlx)).resolve(query)

        assertThat(result).isEqualTo(qbdlxResult)
        coVerify(exactly = 0) { tidal.resolve(any()) }
    }

    /** Tidal has no quality setting: it would save its best, usually 24-bit, where CD was asked for. */
    @Test
    fun `CD downloads - Qobuz keeps the lead, the user's own Tidal server right after`() = runTest {
        defaultOrderAnyQuality()
        downloadTier = LosslessQualityTier.CD
        ownTidalServer.value = "https://tidal.mine.example"
        val tidalResult = flacResult("tidal_bitchord")
        val qbdlx = fakeSource("qbdlx_qobuz", null)
        val tidal = fakeSource("tidal_bitchord", tidalResult)

        assertThat(registry(linkedSetOf(qbdlx, tidal)).resolve(query)).isEqualTo(tidalResult)
        coVerifyOrder {
            qbdlx.resolve(any())
            tidal.resolve(any())
        }
    }

    @Test
    fun `Max downloads - the user's own Tidal server leads`() = runTest {
        defaultOrderAnyQuality()
        downloadTier = LosslessQualityTier.MAX
        ownTidalServer.value = "https://tidal.mine.example"
        val tidalResult = flacResult("tidal_bitchord")
        val qbdlx = fakeSource("qbdlx_qobuz", flacResult("qbdlx_qobuz"))
        val tidal = fakeSource("tidal_bitchord", tidalResult)

        assertThat(registry(linkedSetOf(qbdlx, tidal)).resolve(query)).isEqualTo(tidalResult)
        coVerify(exactly = 0) { qbdlx.resolve(any()) }
    }

    // -- The play order (add-ons plan phase 4 §2.8): one order for downloads and streaming --

    @Test
    fun `with nothing saved an add-on is asked after Qobuz and Tidal - where streaming asks it too`() = runTest {
        defaultOrderAnyQuality()
        // Owner decision Q3. An add-on's download source is `addon:<id>`, the same key its stream rung has.
        val sources = linkedSetOf(
            fakeSource("addon:mine", null),
            fakeSource("tidal_bitchord", null),
            fakeSource("qbdlx_qobuz", null),
        )
        val registry = registry(sources)
        assertThat(registry.resolve(query)).isNull()
        val (addon, tidal, qbdlx) = sources.toList()
        coVerifyOrder {
            qbdlx.resolve(any())
            tidal.resolve(any())
            addon.resolve(any())
        }
        // The same keys, in the same order, the stream chain walks.
        assertThat(registry.orderedSources().map { PlayOrder.keyOfSource(it.id) })
            .containsExactlyElementsIn(PlayOrder.effective(null, listOf("addon:mine")).keys).inOrder()
    }

    @Test
    fun `downloads follow the saved play order`() = runTest {
        defaultOrderAnyQuality()
        savedOrder.value = listOf("addon:mine", "tidal", "qobuz")
        val sources = linkedSetOf(
            fakeSource("qbdlx_qobuz", null),
            fakeSource("tidal_bitchord", null),
            fakeSource("addon:mine", null),
            fakeSource("addon:new", null), // came on after the drag: last
        )
        val registry = registry(sources)
        assertThat(registry.resolve(query)).isNull()
        val (qbdlx, tidal, mine, new) = sources.toList()
        coVerifyOrder {
            mine.resolve(any())
            tidal.resolve(any())
            qbdlx.resolve(any())
            new.resolve(any())
        }
        assertThat(registry.orderedSources().map { it.id }).containsExactly("addon:mine", "tidal_bitchord", "qbdlx_qobuz", "addon:new").inOrder()
    }

    @Test
    fun `the add-on dragged first serves the download`() = runTest {
        defaultOrderAnyQuality()
        savedOrder.value = listOf("addon:mine", "qobuz", "tidal")
        val mineResult = flacResult("addon:mine")
        val qbdlx = fakeSource("qbdlx_qobuz", flacResult("qbdlx_qobuz"))
        val mine = fakeSource("addon:mine", mineResult)

        assertThat(registry(linkedSetOf(qbdlx, mine)).resolve(query)).isEqualTo(mineResult)
        coVerify(exactly = 0) { qbdlx.resolve(any()) }
    }

    @Test
    fun `once the order is saved the own-server rule no longer moves Tidal`() = runTest {
        defaultOrderAnyQuality()
        ownTidalServer.value = "https://tidal.mine.example"
        savedOrder.value = listOf("qobuz", "tidal")
        val qbdlx = fakeSource("qbdlx_qobuz", null)
        val tidal = fakeSource("tidal_bitchord", null)

        assertThat(registry(linkedSetOf(tidal, qbdlx)).resolve(query)).isNull()
        coVerifyOrder {
            qbdlx.resolve(any())
            tidal.resolve(any())
        }
    }

    @Test
    fun `own Tidal server first moves only Tidal - every other source keeps its place`() = runTest {
        defaultOrderAnyQuality()
        ownTidalServer.value = "https://tidal.mine.example"
        val misses = linkedSetOf(
            fakeSource("lucida", null), // unranked: appended after the default order
            fakeSource("tidal_bitchord", null),
            fakeSource("qbdlx_qobuz", null),
        )

        assertThat(registry(misses).resolve(query)).isNull()
        val (lucida, tidal, qbdlx) = misses.toList()
        coVerifyOrder {
            tidal.resolve(any())
            qbdlx.resolve(any())
            lucida.resolve(any())
        }
    }
}
