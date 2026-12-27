package com.stash.feature.library.madeforyou

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/** Stash Bot's page holds a [session] for as long as it is open. What is being made then goes on without it ([BotMaking]). */
@HiltViewModel
class MadeForYouViewModel @Inject constructor(private val making: BotMaking, savedState: SavedStateHandle) : ViewModel() {
    val session: BotSession = making.open(savedState.get<Long>("playlistId")?.takeIf { it > 0 }, savedState.get<String>("ask").orEmpty())

    /** The page came in front of the listener, or went out of sight. */
    fun shown(visible: Boolean) = making.shown(session, visible)

    override fun onCleared() = making.left(session)
}
