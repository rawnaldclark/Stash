package com.stash.core.media.streaming

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.SimpleCache
import com.stash.core.data.prefs.StreamCacheLimitPreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Settings' handle on the streamed-song cache ([StreamCache]): its limit, what it holds now, and Clear.
 * Only that cache: downloads, pictures and search previews are separate and never touched here.
 */
@OptIn(UnstableApi::class)
@Singleton
class StreamCacheController @Inject constructor(
    @StreamCache private val cache: SimpleCache,
    private val evictor: AdjustableCacheEvictor,
    private val preference: StreamCacheLimitPreference,
) {
    /** The saved limit in bytes. */
    val limitBytes: Flow<Long> = preference.limitBytes

    /** Bytes the cache holds now, read from the cache itself. Cheap (it sums the span index), still off the main thread. */
    suspend fun usedBytes(): Long = withContext(Dispatchers.IO) { cache.cacheSpace }

    /**
     * Saves [mb] and applies it at once: a lower limit evicts the songs played longest ago until the cache fits.
     * A song playing from the cache keeps its open file, so it plays on.
     */
    suspend fun setLimitMb(mb: Long) {
        preference.setLimitMb(mb)
        withContext(Dispatchers.IO) { evictor.setMaxBytes(cache, mb * 1024 * 1024) }
    }

    /**
     * Empties the song cache and returns the bytes it freed. Removing a span deletes its file; a reader that already
     * opened that file keeps reading it (the OS holds it until the reader closes), and a later seek into a cleared
     * range streams again, which is what the cache's own error fallback ([androidx.media3.datasource.cache.CacheDataSource]
     * FLAG_IGNORE_CACHE_ON_ERROR) covers.
     */
    suspend fun clear(): Long = withContext(Dispatchers.IO) {
        val before = cache.cacheSpace
        for (key in cache.keys.toList()) {
            runCatching { cache.removeResource(key) }
        }
        (before - cache.cacheSpace).coerceAtLeast(0L)
    }
}
