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
 * The registry the app's seams read when Mornye is on: the add-ons read over HTTP ([InTreeAddonRegistry]) and the ones that
 * are not ([ExtraAddons]: Mornye extensions), in that order, so a Mornye extension follows the others in the play order until
 * the person drags it. (A build with Mornye off does not use this at all: see `AddonsModule`.)
 */
@Singleton
class MergedAddonRegistry(
    read: StateFlow<List<InstalledAddon>>,
    extras: ExtraAddons,
    scope: CoroutineScope,
) : AddonRegistry {
    @Inject
    constructor(inTree: InTreeAddonRegistry, extras: ExtraAddons) :
        this(inTree.addons, extras, CoroutineScope(SupervisorJob() + Dispatchers.Default))

    override val addons: StateFlow<List<InstalledAddon>> =
        combine(read, extras.addons) { fromHttp, other -> if (other.isEmpty()) fromHttp else fromHttp + other }
            .stateIn(scope, SharingStarted.Eagerly, read.value + extras.addons.value)
}
