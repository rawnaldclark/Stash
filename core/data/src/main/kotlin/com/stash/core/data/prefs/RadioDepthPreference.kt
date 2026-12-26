package com.stash.core.data.prefs

import com.stash.core.data.radio.v2.RadioDepth
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * How far a station reaches (Close / Mixed / Far out), as last chosen on the Start a radio sheet or in Settings >
 * Playback. Autoplay uses it too, so a listener who likes Far out keeps getting it. Stored beside the engine choice
 * ([RadioEnginePreferencesManager]).
 */
interface RadioDepthPreference {
    suspend fun depth(): RadioDepth
    suspend fun setDepth(depth: RadioDepth)

    /** The saved reach as it changes, for Settings > Playback's Radio reach row. By default the one value [depth] reads. */
    val depths: Flow<RadioDepth> get() = flow { emit(depth()) }

    companion object {
        /** Always [RadioDepth.DEFAULT]; for tests and hand-built players. */
        val Default: RadioDepthPreference = object : RadioDepthPreference {
            override suspend fun depth(): RadioDepth = RadioDepth.DEFAULT
            override suspend fun setDepth(depth: RadioDepth) = Unit
        }
    }
}
