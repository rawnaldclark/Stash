package com.stash.app.navigation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.navigation.MusicPage
import com.stash.core.data.navigation.MusicPageFinder
import com.stash.core.data.navigation.MusicPageLookups
import com.stash.core.model.MusicPageQuery
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/**
 * Every menu's "View Artist" and "View Album", for the whole app (the scaffold provides it as
 * [com.stash.core.ui.components.LocalMusicPages] and opens what [found] delivers). The lookup itself is
 * [MusicPageFinder]'s; [MusicPageLookups] runs one at a time (a repeat tap is ignored, another song's replaces it)
 * and says when one is slow ([looking]). Outlives a rotation, so the page still opens after one.
 */
@HiltViewModel
class MusicPagesViewModel @Inject constructor(
    finder: MusicPageFinder,
) : ViewModel() {

    private val lookups = MusicPageLookups<MusicPageTicket>(viewModelScope) { kind, song ->
        when (kind) {
            MusicPage.Kind.ARTIST -> finder.artistPage(song)
            MusicPage.Kind.ALBUM -> finder.albumPage(song)
        }
    }

    /** A found page and the request's ticket. */
    val found: Flow<MusicPageLookups.Answer<MusicPageTicket>> = lookups.found

    /** What a slow lookup is for, while it runs; null otherwise. */
    val looking: StateFlow<MusicPage.Kind?> = lookups.looking

    /** Whether pages are looked up online now ([MusicPageFinder.looksUp]). */
    val looksUp: StateFlow<Boolean> = finder.looksUp.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun viewArtist(song: MusicPageQuery, ticket: MusicPageTicket) = lookups.ask(MusicPage.Kind.ARTIST, song, ticket)

    fun viewAlbum(song: MusicPageQuery, ticket: MusicPageTicket) = lookups.ask(MusicPage.Kind.ALBUM, song, ticket)
}

/**
 * Where the listener was when they asked for a page: the page on screen ([entryId], its back stack entry) and whether
 * the player was open. The page opens only if both are unchanged when the answer comes, so a page never opens by
 * itself after the listener went Back, moved on, or closed the player.
 */
data class MusicPageTicket(val entryId: String?, val playerOpen: Boolean)
