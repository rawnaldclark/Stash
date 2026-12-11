package com.stash.data.download.lossless.tidal

import com.google.common.truth.Truth.assertThat
import com.stash.addons.contract.AddonKind
import com.stash.addons.contract.Manifest
import com.stash.addons.contract.Resource
import com.stash.addons.contract.StreamCapabilities
import com.stash.core.addons.InstalledAddon
import com.stash.core.data.discography.TidalAlbumException
import com.stash.core.data.discography.TidalAlbumException.Reason
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test

class TidalAddonFinderTest {

    private fun tidal(vararg resources: String, firstParty: Boolean = true) = InstalledAddon(
        base = "https://addon.example/v1/token/",
        manifest = Manifest(
            stash = 1, id = "tidal", name = "Tidal", version = "2.0.0", kind = AddonKind.SERVER,
            resources = resources.toList(),
            stream = StreamCapabilities(cors = false, manifests = listOf("none"), tiers = listOf("high", "lossless")),
        ),
        firstParty = firstParty,
    )

    private val full = tidal("search", "stream", "album", "track")
    private val old = tidal("search", "stream")

    private fun finder(
        addons: MutableStateFlow<List<InstalledAddon>>,
        off: Boolean = false,
        settled: () -> Boolean = { true },
        onRefresh: () -> Unit = {},
    ) = TidalAddonFinder(addons, { off }, { settled() }, { onRefresh() }, waitMs = 80)

    private fun reasonOf(block: suspend () -> Unit): Reason? = runBlocking {
        try { block(); null } catch (e: TidalAlbumException) { e.reason }
    }

    @Test fun `a loaded add-on that lists the route is found`() = runBlocking {
        assertThat(finder(MutableStateFlow(listOf(full))).find(Resource.ALBUM)).isEqualTo(full)
    }

    @Test fun `an empty registry before the config applied waits, then offers Retry`() {
        val r = reasonOf { finder(MutableStateFlow(emptyList()), settled = { false }).find(Resource.ALBUM) }
        assertThat(r).isEqualTo(Reason.LOADING)
        assertThat(Reason.LOADING.canRetry).isTrue()
    }

    @Test fun `the add-on arriving while it waits is used`() = runBlocking<Unit> {
        val flow = MutableStateFlow<List<InstalledAddon>>(emptyList())
        val f = TidalAddonFinder(flow, { false }, { false }, {}, waitMs = 5_000)
        val found = async { f.find(Resource.ALBUM) }
        delay(30)
        flow.value = listOf(full)
        assertThat(found.await()).isEqualTo(full)
    }

    @Test fun `an empty registry after the config applied is really not set up`() {
        val r = reasonOf { finder(MutableStateFlow(emptyList()), settled = { true }).find(Resource.ALBUM) }
        assertThat(r).isEqualTo(Reason.NO_ADDON)
    }

    @Test fun `still reading counts as not settled, so the add-on that lands in the gap is found`() = runBlocking<Unit> {
        val flow = MutableStateFlow<List<InstalledAddon>>(emptyList())
        val reading = java.util.concurrent.atomic.AtomicBoolean(true)
        val f = TidalAddonFinder(flow, { false }, { !reading.get() }, {}, waitMs = 5_000)
        val found = async { f.find(Resource.ALBUM) }
        delay(30)
        flow.value = listOf(full)
        reading.set(false)
        assertThat(found.await()).isEqualTo(full)
    }

    @Test fun `a third-party add-on called tidal is not Stash's`() {
        val r = reasonOf { finder(MutableStateFlow(listOf(tidal("album", firstParty = false)))).find(Resource.ALBUM) }
        assertThat(r).isEqualTo(Reason.NO_ADDON)
    }

    @Test fun `switched off says so and never waits or refreshes`() {
        var refreshed = false
        val r = reasonOf { finder(MutableStateFlow(listOf(old)), off = true, onRefresh = { refreshed = true }).find(Resource.ALBUM) }
        assertThat(r).isEqualTo(Reason.SWITCHED_OFF)
        assertThat(refreshed).isFalse()
    }

    @Test fun `a stale manifest is read again once and then used`() = runBlocking {
        val flow = MutableStateFlow(listOf(old))
        var refreshes = 0
        val f = finder(flow, onRefresh = { refreshes++; flow.value = listOf(full) })
        assertThat(f.find(Resource.TRACK)).isEqualTo(full)
        assertThat(refreshes).isEqualTo(1)
    }

    @Test fun `a manifest still without the route after the refresh says updating, with Retry`() {
        var refreshes = 0
        val r = reasonOf { finder(MutableStateFlow(listOf(old)), onRefresh = { refreshes++ }).find(Resource.ALBUM) }
        assertThat(r).isEqualTo(Reason.UPDATING)
        assertThat(refreshes).isEqualTo(1)
        assertThat(Reason.UPDATING.canRetry).isTrue()
    }

    @Test fun `an album with no songs has its own words and no Retry`() {
        assertThat(Reason.EMPTY.canRetry).isFalse()
        assertThat(Reason.EMPTY.message).isEqualTo("This album has no songs Tidal can play here.")
    }
}
