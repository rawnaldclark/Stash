package com.stash.data.download.lossless

import com.google.common.truth.Truth.assertThat
import com.stash.core.addons.InTreeAddonRegistry
import com.stash.data.download.lossless.addon.AddonOverview
import com.stash.data.download.lossless.quota.LosslessQuota
import com.stash.data.download.lossless.quota.LosslessQuotaRefresher
import com.stash.data.download.lossless.relay.TidalRelay
import com.stash.data.download.lossless.tidal.TidalClient
import com.stash.data.download.lossless.tidal.TidalWires
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test

/** What [SourceProbe] reports for each kind of row, and what it never asks. */
class SourceProbeTest {

    private val server = MockWebServer()
    private val availability: LosslessAvailability = mockk()
    private val wires: TidalWires = mockk()
    private val tidalClient: TidalClient = mockk { every { isBusy() } returns false }
    private val allowanceRead: LosslessQuotaRefresher = mockk()
    private val quota = LosslessQuota.inMemory { NOW_MS }
    private val registry: InTreeAddonRegistry = mockk(relaxed = true)
    private val overview: AddonOverview = mockk()
    private lateinit var probe: SourceProbe

    @Before fun setUp() {
        server.start()
        coEvery { wires.switchedOff() } returns false
        probe = SourceProbe(availability, wires, tidalClient, allowanceRead, quota, registry, overview, OkHttpClient())
    }

    @After fun tearDown() { server.shutdown() }

    private fun base() = server.url("/").toString().trimEnd('/')

    private val qobuzRow = RoutingRow(PlayOrder.QOBUZ, "Your Qobuz account", "connected", RoutingState.CONNECTED)
    private val tidalRow = RoutingRow(PlayOrder.TIDAL, "Tidal", "configured", RoutingState.CONFIGURED)

    private fun ownServer() {
        coEvery { wires.routeIfOn() } returns TidalWires.Route.Relay(TidalRelay(base(), "tok-123", userOwned = true))
    }

    private fun stashTidal() {
        coEvery { wires.routeIfOn() } returns TidalWires.Route.Relay(TidalRelay(base(), null, userOwned = false))
    }

    private fun checkTidal(): ProbeState? = runBlocking { probe.probeAll(listOf(tidalRow))[PlayOrder.TIDAL] }

    // -- the user's own Tidal server: strict, and outside the allowance --------

    @Test fun `own server answering 2xx is Ready, with its token sent and no allowance read`() {
        ownServer()
        server.enqueue(MockResponse().setResponseCode(200))

        assertThat(checkTidal()).isEqualTo(ProbeState.Ready)
        assertThat(server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("X-Access-Token")).isEqualTo("tok-123")
        coVerify(exactly = 0) { allowanceRead.refreshNow() }
    }

    @Test fun `own server is strict, so 404 401 403 and 500 are all Not answering`() {
        ownServer()
        for (code in listOf(404, 401, 403, 500)) {
            server.enqueue(MockResponse().setResponseCode(code))
            assertThat(checkTidal()).isEqualTo(ProbeState.NotAnswering)
        }
        coVerify(exactly = 0) { allowanceRead.refreshNow() }
    }

    @Test fun `own server redirect is not followed and is Not answering`() {
        ownServer()
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "${base()}/elsewhere"))
        server.enqueue(MockResponse().setResponseCode(200))

        assertThat(checkTidal()).isEqualTo(ProbeState.NotAnswering)
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test fun `a spent allowance never shows on the own server`() {
        quota.onQuotaBody("""{"used":500,"limit":500,"resetsAt":$RESET_SEC,"supporter":false}""")
        assertThat(quota.isSpent()).isTrue()
        ownServer()
        server.enqueue(MockResponse().setResponseCode(200))

        assertThat(checkTidal()).isEqualTo(ProbeState.Ready)
        coVerify(exactly = 0) { allowanceRead.refreshNow() }
    }

    // -- Stash's Tidal: the signed allowance read ------------------------------

    @Test fun `Stash's Tidal is Ready when the signed allowance read answers, and sends no request of its own`() {
        stashTidal()
        coEvery { allowanceRead.refreshNow() } returns true

        assertThat(checkTidal()).isEqualTo(ProbeState.Ready)
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test fun `Stash's Tidal is Not answering when the allowance read gets no good answer`() {
        stashTidal()
        coEvery { allowanceRead.refreshNow() } returns false

        assertThat(checkTidal()).isEqualTo(ProbeState.NotAnswering)
    }

    @Test fun `Stash's Tidal shows Limit reached once the day's allowance is spent`() {
        stashTidal()
        coEvery { allowanceRead.refreshNow() } coAnswers {
            quota.onQuotaBody("""{"used":500,"limit":500,"resetsAt":$RESET_SEC,"supporter":false}""")
            true
        }

        assertThat(checkTidal()).isEqualTo(ProbeState.LimitReached)
    }

    @Test fun `Tidal switched off in Add-ons is Off and asks nothing`() {
        coEvery { wires.switchedOff() } returns true

        assertThat(checkTidal()).isEqualTo(ProbeState.Off)
        coVerify(exactly = 0) { allowanceRead.refreshNow() }
    }

    // -- Qobuz: a stored login, no network --------------------------------------

    @Test fun `Qobuz with a live login is Ready`() {
        coEvery { availability.ownAccountLiveNow() } returns true

        assertThat(runBlocking { probe.probeAll(listOf(qobuzRow)) }).containsExactly(PlayOrder.QOBUZ, ProbeState.Ready)
    }

    @Test fun `Qobuz in its cooldown after one 401 is Paused, not Not answering`() {
        coEvery { availability.ownAccountLiveNow() } returns false

        assertThat(runBlocking { probe.probeAll(listOf(qobuzRow)) }).containsExactly(PlayOrder.QOBUZ, ProbeState.Paused)
    }

    // -- rows that are not set up ------------------------------------------------

    @Test fun `rows that are not set up are not probed and get no verdict`() {
        val notConnected = qobuzRow.copy(detail = "not connected", state = RoutingState.NOT_CONFIGURED)
        val switchedOff = tidalRow.copy(detail = "switched off", state = RoutingState.NOT_CONFIGURED)

        val result = runBlocking { probe.probeAll(listOf(notConnected, switchedOff)) }

        assertThat(result).isEmpty()
        coVerify(exactly = 0) { availability.ownAccountLiveNow() }
        coVerify(exactly = 0) { registry.refresh(any()) }
    }

    // -- add-ons: the status Settings › Add-ons shows ---------------------------

    private fun addonRow(status: AddonOverview.Status) = AddonOverview.Row(
        key = PlayOrder.addonKey("demo"), kind = AddonOverview.Kind.ADDON, name = "Demo", host = null,
        mark = AddonOverview.Mark.NOT_MADE_BY_STASH, status = status, on = true, canSwitch = true,
        canRemove = true, playsSongs = true,
    )

    private fun checkAddon(status: AddonOverview.Status, circuitOpen: Boolean = false): ProbeState? {
        val row = addonRow(status)
        every { overview.state } returns flowOf(AddonOverview.State(order = listOf(row), loaded = true))
        coEvery { overview.paused(row) } returns circuitOpen
        val rr = RoutingRow(row.key, "Demo", "add-on", RoutingState.CONFIGURED)
        return runBlocking { probe.probeAll(listOf(rr))[row.key] }
    }

    @Test fun `a working add-on is Ready`() {
        assertThat(checkAddon(AddonOverview.Status.WORKING)).isEqualTo(ProbeState.Ready)
    }

    @Test fun `a working add-on whose circuit is open is Paused`() {
        assertThat(checkAddon(AddonOverview.Status.WORKING, circuitOpen = true)).isEqualTo(ProbeState.Paused)
    }

    @Test fun `an add-on set aside by the health gate is Paused`() {
        assertThat(checkAddon(AddonOverview.Status.SENT_WRONG_FILE)).isEqualTo(ProbeState.Paused)
    }

    @Test fun `an add-on that needs a new link or cannot be reached is Not answering`() {
        assertThat(checkAddon(AddonOverview.Status.NEEDS_NEW_LINK)).isEqualTo(ProbeState.NotAnswering)
        assertThat(checkAddon(AddonOverview.Status.NOT_REACHABLE)).isEqualTo(ProbeState.NotAnswering)
    }

    @Test fun `an add-on switched off is Off`() {
        assertThat(checkAddon(AddonOverview.Status.OFF)).isEqualTo(ProbeState.Off)
    }

    @Test fun `the manifest pass is not forced`() {
        checkAddon(AddonOverview.Status.WORKING)

        coVerify(exactly = 1) { registry.refresh(false) }
        coVerify(exactly = 0) { registry.refresh(true) }
    }

    private companion object {
        const val NOW_MS = 1_792_238_400_000L
        const val RESET_SEC = 1_792_281_600L
    }
}
