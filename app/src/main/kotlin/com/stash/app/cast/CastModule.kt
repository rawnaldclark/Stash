package com.stash.app.cast

import com.stash.core.media.cast.CastDevices
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** The session sees one speaker regardless of how the phone talks to it. */
@Module
@InstallIn(SingletonComponent::class)
abstract class CastModule {
    @Binds
    abstract fun bindCastDevices(impl: SpeakerDevices): CastDevices
}
