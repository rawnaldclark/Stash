package com.stash.core.media.streaming

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import java.util.TreeSet

/**
 * Media3's least-recently-used evictor with a limit that can change while the cache is open.
 *
 * `SimpleCache` allows one instance per folder per process, so a new limit cannot be applied by building a new
 * cache while songs play from the old one. [setMaxBytes] changes the limit in place and, when it went down,
 * evicts the longest-ago-played spans straight away.
 *
 * Everything here runs under the cache's own monitor: `SimpleCache` calls the `on...` methods from its
 * synchronized methods, and [setMaxBytes] takes the same monitor, so [currentSize] and the span set never race.
 */
@UnstableApi
class AdjustableCacheEvictor(initialMaxBytes: Long) : CacheEvictor {

    private val leastRecentlyUsed = TreeSet<CacheSpan> { a, b ->
        val delta = a.lastTouchTimestamp - b.lastTouchTimestamp
        when {
            delta == 0L -> a.compareTo(b)
            delta < 0 -> -1
            else -> 1
        }
    }
    private var currentSize = 0L

    @Volatile
    var maxBytes: Long = initialMaxBytes
        private set

    /** Sets the limit and evicts down to it now. Safe to call while the cache is playing a song. */
    fun setMaxBytes(cache: Cache, bytes: Long) {
        synchronized(cache) {
            maxBytes = bytes
            evictCache(cache, 0)
        }
    }

    override fun requiresCacheSpanTouches(): Boolean = true

    override fun onCacheInitialized() = Unit

    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
        if (length != C.LENGTH_UNSET.toLong()) evictCache(cache, length)
    }

    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        leastRecentlyUsed.add(span)
        currentSize += span.length
        evictCache(cache, 0)
    }

    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        leastRecentlyUsed.remove(span)
        currentSize -= span.length
    }

    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        onSpanRemoved(cache, oldSpan)
        onSpanAdded(cache, newSpan)
    }

    private fun evictCache(cache: Cache, requiredSpace: Long) {
        while (currentSize + requiredSpace > maxBytes && leastRecentlyUsed.isNotEmpty()) {
            cache.removeSpan(leastRecentlyUsed.first())
        }
    }
}
