package com.stash.core.media.streaming

import android.content.Context
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.SimpleCache
import com.stash.core.data.prefs.StreamCacheLimitPreference
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import javax.inject.Qualifier
import javax.inject.Singleton

/**
 * Hilt qualifier for the streaming [SimpleCache].
 *
 * Disambiguates from the existing preview [SimpleCache] (see
 * `PreviewCacheModule`) — Hilt would otherwise fail with multiple bindings
 * for the same type. Consumers must inject the streaming cache as:
 *
 * ```
 * @StreamCache private val streamCache: SimpleCache
 * ```
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class StreamCache

/**
 * Hilt-provides the Media3 [SimpleCache] used to cache streamed bytes
 * from online playback (Qobuz, Tidal, YouTube).
 *
 * Separate cache instance from `PreviewCacheModule` so eviction policies
 * don't collide — short preview snippets and full streamed tracks have
 * different LRU footprints. Limit set in Settings (default 500 MB), on disk under
 * `<cacheDir>/stream_cache/` (OS may evict on storage pressure, which is
 * fine — streamed bytes are throwaway).
 */
@Module
@InstallIn(SingletonComponent::class)
object StreamCacheModule {
    private const val CACHE_DIR = "stream_cache"

    /**
     * The evictor, shared with [StreamCacheController] so the limit can change while the cache is open. It starts at
     * the saved limit (500 MB until the user moves the slider in Settings). The one blocking read of a small
     * DataStore here is next to the disk work building the cache already does.
     */
    @Provides
    @Singleton
    fun provideStreamCacheEvictor(preference: StreamCacheLimitPreference): AdjustableCacheEvictor {
        val bytes = runCatching { runBlocking(Dispatchers.IO) { preference.limitBytes.first() } }
            .getOrDefault(StreamCacheLimitPreference.DEFAULT_BYTES)
        return AdjustableCacheEvictor(bytes)
    }

    @Provides
    @Singleton
    @StreamCache
    fun provideStreamCache(
        @ApplicationContext context: Context,
        evictor: AdjustableCacheEvictor,
    ): SimpleCache {
        val dir = File(context.cacheDir, CACHE_DIR).also { it.mkdirs() }
        // Separate database provider per cache instance (Media3 requirement;
        // sharing across SimpleCache instances corrupts internal state).
        return SimpleCache(dir, evictor, StandaloneDatabaseProvider(context))
    }
}
