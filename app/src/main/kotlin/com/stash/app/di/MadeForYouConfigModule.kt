package com.stash.app.di

import com.stash.app.BuildConfig
import com.stash.core.data.madeforyou.MadeForYouConfig
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * "Made for you": the playlists Worker's address, from BuildConfig (release: playlists.stashfm.app; debug: the same,
 * or local.properties `playlists.baseUrl`). `core:data` only sees [MadeForYouConfig].
 */
@Module
@InstallIn(SingletonComponent::class)
object MadeForYouConfigModule {
    @Provides
    @Singleton
    fun provideMadeForYouConfig(): MadeForYouConfig = MadeForYouConfig(BuildConfig.PLAYLISTS_BASE_URL)
}
