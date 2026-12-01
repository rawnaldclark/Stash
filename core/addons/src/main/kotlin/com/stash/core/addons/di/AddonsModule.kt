package com.stash.core.addons.di

import com.stash.core.addons.AddonRegistry
import com.stash.core.addons.EngineMornyeTransport
import com.stash.core.addons.ExtraAddons
import com.stash.core.addons.InTreeAddonRegistry
import com.stash.core.addons.MergedAddonRegistry
import com.stash.core.addons.MornyeAddons
import com.stash.core.addons.MornyeTransport
import com.stash.core.addons.NoMornyeTransport
import com.stash.core.mornye.MornyeEngine
import dagger.Binds
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * The add-on registry. Its inputs (the signed config's default add-ons, the user's own add-ons,
 * the kept manifests) and the client's ports (rate gate, first-party rule, install signer, host
 * options) are bound next to the pieces they adapt, in `:data:download` (`AddonHostModule`).
 *
 * What the seams read ([AddonRegistry]) is the in-tree registry merged with the add-ons that do not come over HTTP: Mornye
 * extensions ([MornyeAddons]), asked in this process ([MornyeTransport]). **When Mornye is not on in this build** (or its
 * library is not there) none of that exists: the registry is the in-tree one itself, with no merge in between, and the
 * transport is the one that refuses every call, so a build without Mornye behaves exactly as it did before.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class AddonsModule {

    @Binds
    @Singleton
    abstract fun bindExtraAddons(impl: MornyeAddons): ExtraAddons

    companion object {
        @Provides
        @Singleton
        fun provideAddonRegistry(
            inTree: InTreeAddonRegistry,
            merged: Lazy<MergedAddonRegistry>,
            engine: MornyeEngine,
        ): AddonRegistry = if (engine.isAvailable) merged.get() else inTree

        @Provides
        @Singleton
        fun provideMornyeTransport(engine: MornyeEngine, real: Lazy<EngineMornyeTransport>): MornyeTransport =
            if (engine.isAvailable) real.get() else NoMornyeTransport
    }
}
