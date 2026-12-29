package com.stash.app.di

import android.content.Context
import com.stash.app.BuildConfig
import com.stash.core.common.isActiveNetworkMetered
import com.stash.core.mornye.MornyeEngine
import com.stash.core.mornye.MornyeEngines
import com.stash.core.mornye.MornyePlays
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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

    /** What each stream URL of an extension's song names, and the engine jobs behind them (see [MornyePlays]). */
    @Provides
    @Singleton
    fun provideMornyePlays(engine: MornyeEngine, @ApplicationContext context: Context): MornyePlays =
        MornyePlays(
            engine,
            CoroutineScope(SupervisorJob() + Dispatchers.Default),
            // A song that was not ready in time goes on for the next ask of it, but never on mobile data.
            mayFinish = { !isActiveNetworkMetered(context) },
        )

    /** Keeps songs from extensions in the library: two at a time (one while a play is going on), so a play never waits behind them. */
    @Provides
    @Singleton
    fun provideMornyeKeeper(engine: MornyeEngine, plays: MornyePlays): com.stash.core.mornye.MornyeKeeper =
        // Two keeps at once when nothing is playing, one while a play is going on (it keeps the other slots).
        com.stash.core.mornye.MornyeKeeper(
            engine, limit = { if (plays.isBusy()) 1 else 2 }, cached = { key, id, quality -> plays.cachedSong(key, id, quality) },
        )

    @Provides
    @Singleton
    fun provideMornyeEngine(@ApplicationContext context: Context): MornyeEngine =
        MornyeEngines.create(context, BuildConfig.VERSION_NAME, enabled = BuildConfig.MORNYE_ENABLED)
}
