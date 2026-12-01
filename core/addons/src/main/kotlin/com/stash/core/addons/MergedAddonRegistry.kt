package com.stash.core.addons

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/**
 * The registry the app's seams read: the add-ons read over HTTP ([InTreeAddonRegistry]) and the ones that are not
 * ([ExtraAddons]: Mornye extensions), in that order, so a Mornye extension follows the others in the play order until the
 * person drags it. With no extras it is the in-tree list as it stands.
 */
@Singleton
class MergedAddonRegistry @Inject constructor(
    inTree: InTreeAddonRegistry,
    extras: ExtraAddons,
) : AddonRegistry {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override val addons: StateFlow<List<InstalledAddon>> =
        combine(inTree.addons, extras.addons) { read, other -> if (other.isEmpty()) read else read + other }
            .stateIn(scope, SharingStarted.Eagerly, inTree.addons.value + extras.addons.value)
}
