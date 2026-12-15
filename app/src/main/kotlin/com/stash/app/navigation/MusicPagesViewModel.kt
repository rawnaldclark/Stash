package com.stash.app.navigation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.navigation.MusicPage
import com.stash.core.data.navigation.MusicPageFinder
import com.stash.core.model.MusicPageQuery
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Every menu's "View Artist" and "View Album", for the whole app (the scaffold provides it as
 * [com.stash.core.ui.components.LocalMusicPages] and opens what [found] delivers). The lookup itself is
 * [MusicPageFinder]'s; this keeps one lookup at a time (a second tap while one runs is ignored) and outlives a
 * rotation, so the page still opens after one.
 */
@HiltViewModel
class MusicPagesViewModel @Inject constructor(
    private val finder: MusicPageFinder,
) : ViewModel() {

    /** A found page and the request's [ticket]. */
    data class Found(val page: MusicPage, val ticket: MusicPageTicket)

    // Buffered: an answer that lands while the scaffold is being recreated waits for it.
    private val _found = Channel<Found>(Channel.BUFFERED)
    val found: Flow<Found> = _found.receiveAsFlow()

    private var lookup: Job? = null

    fun viewArtist(song: MusicPageQuery, ticket: MusicPageTicket) = look(ticket) { finder.artistPage(song) }

    fun viewAlbum(song: MusicPageQuery, ticket: MusicPageTicket) = look(ticket) { finder.albumPage(song) }

    private fun look(ticket: MusicPageTicket, find: suspend () -> MusicPage) {
        if (lookup?.isActive == true) return
        lookup = viewModelScope.launch { _found.send(Found(find(), ticket)) }
    }
}

/**
 * Where the listener was when they asked for a page: the page on screen ([entryId], its back stack entry) and whether
 * the player was open. The page opens only if both are unchanged when the answer comes, so a page never opens by
 * itself after the listener went Back, moved on, or closed the player.
 */
data class MusicPageTicket(val entryId: String?, val playerOpen: Boolean)
