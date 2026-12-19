package com.stash.data.download.lossless.tidal

import com.google.common.truth.Truth.assertThat
import com.stash.addons.contract.AddonKind
import com.stash.addons.contract.Manifest
import com.stash.addons.contract.StreamCapabilities
import com.stash.core.addons.HttpAddonClient
import com.stash.core.addons.InstalledAddon
import com.stash.core.addons.NoUserAddons
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.lossless.bitchord.LegacyRelayWire
import com.stash.data.download.lossless.quota.LosslessQuota
import com.stash.data.download.lossless.relay.LosslessConfigFetcher
import com.stash.data.download.lossless.relay.RelaySigner
import com.stash.data.download.lossless.relay.TidalRelay
import com.stash.data.download.lossless.relay.appVersionProvider
import com.stash.data.download.lossless.relay.supporter
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Test

/** The listener's own Tidal account on [TidalWires]: it rides on the first-party add-on's calls, and nowhere else. */
class TidalWiresAccountTest {

    private val ownEndpoint = MutableStateFlow<String?>(null)
    private val configRelay = MutableStateFlow<TidalRelay?>(TidalRelay(RELAY, "relay-token"))
    private val registry = FixedRegistry()
    private var usable: TidalAccount? = null
    private val account = TidalAccount("secret-token", 42, "DE", 2_000_000_000L)

    private val source = object : TidalAccountSource {
        override suspend fun usable(nowSec: Long): TidalAccount? = usable
        override suspend fun markRejected(token: String) = Unit
    }

    private val firstPartyTidal = InstalledAddon(
        base = "https://tidal.example.workers.dev/v1/tok-123/",
        manifest = Manifest(
            stash = 1, id = "tidal", name = "Tidal", version = "2.0.0", kind = AddonKind.SERVER,
            resources = listOf("search", "resolve", "stream", "download", "quota"),
            stream = StreamCapabilities(cors = false, manifests = listOf("none", "dash"), tiers = listOf("high", "lossless", "hires")),
        ),
        firstParty = true,
    )

    private fun wires(): TidalWires {
        val prefs: LosslessSourcePreferences = mockk {
            every { bitchordEndpoint } returns ownEndpoint
            coEvery { bitchordEndpointNow() } answers { ownEndpoint.value }
            coEvery { bitchordAccessTokenNow() } returns "own-token"
        }
        val config: LosslessConfigFetcher = mockk {
            every { tidalRelay } returns configRelay
            every { relayKey } returns MutableStateFlow("k-secret")
            every { refreshedAt } returns MutableStateFlow(0L)
            coEvery { installId() } returns "install-1"
        }
        val quota = LosslessQuota.inMemory()
        val http = OkHttpClient()
        val addonClient = HttpAddonClient(http, TestAddonHost(), TestAddonHost(), TestAddonHost(), LocalHttp)
        val legacy = LegacyRelayWire(http, RelaySigner(config, supporter(), appVersionProvider()), quota)
        return TidalWires(
            config, registry, legacy, AddonV1Wire(addonClient, quota), TidalDebugSettings.off(),
            OwnTidalServer(NoUserAddons, prefs), accounts = source,
        )
    }

    @Test fun `a usable account rides on the first-party add-on's route`() = runBlocking<Unit> {
        registry.state.value = listOf(firstPartyTidal)
        usable = account
        val route = wires().route() as TidalWires.Route.Addon
        assertThat(route.account).isEqualTo(account)
        assertThat(wires().describe()).isEqualTo("v1 add-on (your Tidal account)")
    }

    @Test fun `no usable account - expired, refused, or none - leaves the add-on's route as it was`() = runBlocking<Unit> {
        registry.state.value = listOf(firstPartyTidal)
        usable = null
        assertThat((wires().route() as TidalWires.Route.Addon).account).isNull()
        assertThat(wires().describe()).isEqualTo("v1 add-on")
    }

    @Test fun `the account never goes to the relay, or to the user's own server`() = runBlocking<Unit> {
        usable = account
        // No add-on: the relay, with no account on it.
        registry.state.value = emptyList()
        val relay = (wires().route() as TidalWires.Route.Relay).relay
        assertThat(relay).isEqualTo(TidalRelay(RELAY, "relay-token"))
        assertThat(wires().describe()).isEqualTo("legacy relay")
        // The user's own server still comes first, and gets nothing of the account.
        registry.state.value = listOf(firstPartyTidal)
        ownEndpoint.value = "https://mine.example/secret-path"
        val own = wires().route() as TidalWires.Route.Relay
        assertThat(own.relay.userOwned).isTrue()
    }

    private companion object {
        const val RELAY = "https://relay.stash.example"
    }
}
