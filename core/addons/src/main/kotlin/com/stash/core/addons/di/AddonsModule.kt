package com.stash.core.addons.di

import com.stash.core.addons.AddonRegistry
import com.stash.core.addons.EngineMornyeTransport
import com.stash.core.addons.ExtraAddons
import com.stash.core.addons.MergedAddonRegistry
import com.stash.core.addons.MornyeAddons
import com.stash.core.addons.MornyeTransport
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * The add-on registry. Its inputs (the signed config's default add-ons, the user's own add-ons,
 * the kept manifests) and the client's ports (rate gate, first-party rule, install signer, host
 * options) are bound next to the pieces they adapt, in `:data:download` (`AddonHostModule`).
 *
 * What the seams read ([AddonRegistry]) is the in-tree registry merged with the add-ons that do not come over HTTP: Mornye
 * extensions ([MornyeAddons]), asked in this process ([MornyeTransport]).
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class AddonsModule {

    @Binds
    @Singleton
    abstract fun bindAddonRegistry(impl: MergedAddonRegistry): AddonRegistry

    @Binds
    @Singleton
    abstract fun bindExtraAddons(impl: MornyeAddons): ExtraAddons

    @Binds
    @Singleton
    abstract fun bindMornyeTransport(impl: EngineMornyeTransport): MornyeTransport
}
