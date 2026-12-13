package com.stash.feature.settings

import android.content.Context
import android.os.StatFs
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.StreamCacheLimitPreference
import com.stash.core.media.streaming.StreamCacheController
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CancellationException
import javax.inject.Inject

/** What the Song cache card shows. Sizes are bytes; [phoneTotalBytes] 0 means the phone's size could not be read. */
data class StreamCacheUiState(
    val limitMb: Long = StreamCacheLimitPreference.DEFAULT_MB,
    val usedBytes: Long = 0,
    val phoneTotalBytes: Long = 0,
    val phoneFreeBytes: Long = 0,
    val clearing: Boolean = false,
)

/** Settings > Library & Storage > Song cache: the limit, what the cache holds now, and Clear cache. */
@HiltViewModel
class StreamCacheViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val controller: StreamCacheController,
) : ViewModel() {

    private val _state = MutableStateFlow(StreamCacheUiState())
    val state: StateFlow<StreamCacheUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            controller.limitBytes.collect { bytes ->
                _state.update { it.copy(limitMb = bytes / (1024 * 1024)) }
                refresh()
            }
        }
    }

    /** Reads the cache's size and the phone's free space again: when the screen opens, and after a change. */
    fun refresh() {
        viewModelScope.launch {
            val used = try {
                controller.usedBytes()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                0L
            }
            val (total, free) = withContext(Dispatchers.IO) { phoneSpace() }
            _state.update { it.copy(usedBytes = used, phoneTotalBytes = total, phoneFreeBytes = free) }
        }
    }

    fun setLimitMb(mb: Long) {
        viewModelScope.launch {
            try {
                controller.setLimitMb(mb)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The old limit stays; the card reads it back from the saved value.
            }
            refresh()
        }
    }

    fun clear() {
        if (_state.value.clearing) return
        _state.update { it.copy(clearing = true) }
        viewModelScope.launch {
            try {
                controller.clear()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Whatever could not be removed stays in the figure below.
            } finally {
                _state.update { it.copy(clearing = false) }
            }
            refresh()
        }
    }

    private fun phoneSpace(): Pair<Long, Long> = try {
        val stat = StatFs(context.cacheDir.absolutePath)
        stat.totalBytes to stat.availableBytes
    } catch (e: Exception) {
        0L to 0L
    }
}
