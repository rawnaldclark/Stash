package com.stash.data.download.lossless.tidal

import com.stash.addons.contract.Resource
import com.stash.core.addons.InstalledAddon
import com.stash.core.addons.NamedRungAddons
import com.stash.core.data.discography.TidalAlbumException
import com.stash.core.data.discography.TidalAlbumException.Reason
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Finds the first-party Tidal add-on for an album or song link, which can arrive before the add-on is there:
 *  - **Not loaded yet.** A link shared while Stash was not running meets an empty registry until the signed config applies
 *    ([settled] false; the window [TidalWires.offSettled] knows). It waits up to [waitMs] for the add-on, then says
 *    [Reason.LOADING] (Retry), never "not set up". Once settled with no add-on, it really is not set up ([Reason.NO_ADDON]).
 *  - **A stored manifest from before the routes existed.** One that lacks [Resource.ALBUM] or [Resource.TRACK] is read
 *    again once ([refresh]); still lacking, [Reason.UPDATING] (Retry), so a stale manifest never blocks a link for good.
 *  - **Switched off** in Settings: [Reason.SWITCHED_OFF].
 */
internal class TidalAddonFinder(
    private val addons: StateFlow<List<InstalledAddon>>,
    private val switchedOff: suspend () -> Boolean,
    private val settled: suspend () -> Boolean,
    private val refresh: suspend () -> Unit,
    private val waitMs: Long = WAIT_MS,
) {
    suspend fun find(resource: Resource): InstalledAddon {
        if (switchedOff()) throw TidalAlbumException(Reason.SWITCHED_OFF)
        var addon = current()
        if (addon == null) {
            if (settled()) throw TidalAlbumException(Reason.NO_ADDON)
            addon = withTimeoutOrNull(waitMs) { addons.map { firstParty(it) }.first { it != null } }
                ?: throw TidalAlbumException(if (settled()) Reason.NO_ADDON else Reason.LOADING)
        }
        if (!addon.offers(resource)) {
            refresh()
            addon = current() ?: throw TidalAlbumException(Reason.LOADING)
            if (!addon.offers(resource)) throw TidalAlbumException(Reason.UPDATING)
        }
        return addon
    }

    private fun current() = firstParty(addons.value)

    private fun firstParty(list: List<InstalledAddon>) = list.firstOrNull { it.firstParty && it.id == NamedRungAddons.TIDAL }

    companion object {
        /** How long a link waits for the add-on to load on a cold start. */
        const val WAIT_MS = 8_000L
    }
}
