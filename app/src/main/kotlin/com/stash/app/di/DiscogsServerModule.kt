package com.stash.app.di

import com.stash.app.BuildConfig
import com.stash.core.data.backcover.DiscogsServer
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** The address `core/data` has its Discogs lookups signed at, from the build (app/build.gradle.kts, discogsServerUrl). */
@Module
@InstallIn(SingletonComponent::class)
object DiscogsServerModule {

    @Provides
    @Singleton
    fun provideDiscogsServer(): DiscogsServer = DiscogsServer(BuildConfig.DISCOGS_SERVER_URL)
}
