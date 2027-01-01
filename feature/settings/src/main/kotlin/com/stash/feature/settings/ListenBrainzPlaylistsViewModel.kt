package com.stash.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.listenbrainz.ListenBrainzPlaylistClient
import com.stash.core.data.listenbrainz.ListenBrainzPreference
import com.stash.feature.settings.components.ListenBrainzWeekly
import com.stash.feature.settings.components.ListenBrainzWeeklyPlaylist
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * The ListenBrainz card's weekly playlists (issue #1113): this week's Weekly Jams and Weekly Exploration, read from
 * ListenBrainz whenever the card is shown with a token stored. Opening one goes to Add from a link, where it is added like a
 * pasted playlist. Kept out of [SettingsViewModel], whose one big state the rest of Settings shares.
 */
@HiltViewModel
class ListenBrainzPlaylistsViewModel @Inject constructor(
    preference: ListenBrainzPreference,
    private val client: ListenBrainzPlaylistClient,
) : ViewModel() {

    /** Bumped by [refresh]: reads the list again (the card's retry, or a new week). */
    private val reads = MutableStateFlow(0)

    @OptIn(ExperimentalCoroutinesApi::class)
    val weekly: StateFlow<ListenBrainzWeekly> =
        combine(preference.token.map { it != null }.distinctUntilChanged(), reads) { connected, _ -> connected }
            .flatMapLatest { connected ->
                flow {
                    if (!connected) {
                        emit(ListenBrainzWeekly.Hidden)
                    } else {
                        emit(ListenBrainzWeekly.Loading)
                        emit(weeklyOf(client.weekly()))
                    }
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ListenBrainzWeekly.Hidden)

    fun refresh() {
        reads.value++
    }

    companion object {
        /** What the card shows for what ListenBrainz answered. */
        internal fun weeklyOf(answer: ListenBrainzPlaylistClient.Weekly): ListenBrainzWeekly = when (answer) {
            ListenBrainzPlaylistClient.Weekly.NotConnected -> ListenBrainzWeekly.Hidden
            ListenBrainzPlaylistClient.Weekly.Unavailable -> ListenBrainzWeekly.Unavailable
            is ListenBrainzPlaylistClient.Weekly.Ok ->
                if (answer.playlists.isEmpty()) {
                    ListenBrainzWeekly.NoneYet
                } else {
                    ListenBrainzWeekly.Ready(answer.playlists.map { ListenBrainzWeeklyPlaylist(it.kind, it.url) })
                }
        }
    }
}
