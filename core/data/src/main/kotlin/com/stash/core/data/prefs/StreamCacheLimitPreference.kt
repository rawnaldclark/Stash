package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.streamCacheLimitDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "stream_cache_limit_preference",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * The most disk the streamed-song cache may use (Settings > Library & Storage > Song cache limit).
 * The slider's stops are [STOPS_MB]; the default, 500 MB, is what the cache was before this setting existed.
 * Only the song cache: downloads, pictures and search previews have their own limits.
 */
@Singleton
class StreamCacheLimitPreference @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val key = longPreferencesKey("stream_cache_limit_mb")

    /** The limit in bytes; a stored value that is not one of the stops falls back to the default. */
    val limitBytes: Flow<Long> = context.streamCacheLimitDataStore.data
        .map { prefs -> toBytes(prefs[key]) }
        .distinctUntilChanged()
        .catch { emit(DEFAULT_BYTES) }

    suspend fun setLimitMb(mb: Long) {
        context.streamCacheLimitDataStore.edit { it[key] = mb }
    }

    companion object {
        /** The slider's stops, in MB: 250 MB, 500 MB, 1 GB, 2 GB, 5 GB, 10 GB. */
        val STOPS_MB: List<Long> = listOf(250L, 500L, 1024L, 2048L, 5120L, 10240L)
        const val DEFAULT_MB: Long = 500L
        const val DEFAULT_BYTES: Long = DEFAULT_MB * 1024 * 1024

        fun toBytes(storedMb: Long?): Long =
            if (storedMb != null && storedMb in STOPS_MB) storedMb * 1024 * 1024 else DEFAULT_BYTES
    }
}
