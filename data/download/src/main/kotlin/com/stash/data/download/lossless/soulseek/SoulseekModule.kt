package com.stash.data.download.lossless.soulseek

import com.stash.data.download.lossless.LosslessSource
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

/** Registers Soulseek in the `Set<LosslessSource>`; it gates itself on being signed in. */
@Module
@InstallIn(SingletonComponent::class)
abstract class SoulseekModule {
    @Binds
    @IntoSet
    abstract fun bindSoulseek(impl: SoulseekLosslessSource): LosslessSource
}
