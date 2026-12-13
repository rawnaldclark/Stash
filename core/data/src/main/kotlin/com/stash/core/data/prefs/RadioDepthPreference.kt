package com.stash.core.data.prefs

import com.stash.core.data.radio.v2.RadioDepth

/**
 * How far a station reaches (Close / Mixed / Far out), as last chosen on the Start a radio sheet. Autoplay uses it
 * too, so a listener who likes Far out keeps getting it. Stored beside the engine choice
 * ([RadioEnginePreferencesManager]).
 */
interface RadioDepthPreference {
    suspend fun depth(): RadioDepth
    suspend fun setDepth(depth: RadioDepth)

    companion object {
        /** Always [RadioDepth.DEFAULT]; for tests and hand-built players. */
        val Default: RadioDepthPreference = object : RadioDepthPreference {
            override suspend fun depth(): RadioDepth = RadioDepth.DEFAULT
            override suspend fun setDepth(depth: RadioDepth) = Unit
        }
    }
}
