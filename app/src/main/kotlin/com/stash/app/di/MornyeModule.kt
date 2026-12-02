package com.stash.app.di

import android.content.Context
import com.stash.app.BuildConfig
import com.stash.core.mornye.MornyeEngine
import com.stash.core.mornye.MornyeEngines
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * The one [MornyeEngine] of the app. The native library keeps one open store per process, so every part that touches
 * Mornye (the debug check, and later the sources and the settings screens) must share this instance: a second engine
 * would replace the first one's downloads. Whether Mornye is on in this build is [BuildConfig.MORNYE_ENABLED]; off, the
 * engine never opens and every call fails.
 */
@Module
@InstallIn(SingletonComponent::class)
object MornyeModule {

    @Provides
    @Singleton
    fun provideMornyeEngine(@ApplicationContext context: Context): MornyeEngine =
        MornyeEngines.create(context, BuildConfig.VERSION_NAME, enabled = BuildConfig.MORNYE_ENABLED)
}
