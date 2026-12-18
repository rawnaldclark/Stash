package com.stash.core.data.prefs

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * "Start radio right away" (Settings > Playback): a radio button starts its station at once, from the saved engine
 * ([RadioEnginePreference]) and reach ([RadioDepthPreference]), instead of opening the Start a radio sheet. Off by
 * default, so nothing changes for anyone who doesn't turn it on. Stored beside the engine and the reach
 * ([RadioEnginePreferencesManager]).
 */
interface RadioStartPreference {
    /** Whether a radio button starts the station at once. False when nothing is stored. */
    val atOnce: Flow<Boolean>

    suspend fun setAtOnce(on: Boolean)

    companion object {
        /** Always off (the sheet opens); the player's default so tests and previews need no store. */
        val Off: RadioStartPreference = object : RadioStartPreference {
            override val atOnce: Flow<Boolean> = flowOf(false)
            override suspend fun setAtOnce(on: Boolean) = Unit
        }
    }
}
