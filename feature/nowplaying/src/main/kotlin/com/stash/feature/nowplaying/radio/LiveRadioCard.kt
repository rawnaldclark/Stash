package com.stash.feature.nowplaying.radio

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.stash.core.media.PlayerRepository
import com.stash.core.media.radio.RadioFavourites
import com.stash.core.model.Broadcast
import com.stash.core.ui.components.BlurredCoverBackdrop
import com.stash.core.ui.icons.RadioSignalGlyph
import com.stash.core.ui.theme.SpaceGrotesk
import com.stash.core.ui.theme.StashElevation
import com.stash.feature.nowplaying.R
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** What Home's Live radio card says: the station that is [live], else the names of the [favourites] saved first. */
internal data class LiveRadioCardState(val live: Broadcast? = null, val favourites: List<String> = emptyList())

/** Reads only what the phone already knows: Home asks the station directory nothing. */
@HiltViewModel
class LiveRadioCardViewModel @Inject constructor(player: PlayerRepository, favourites: RadioFavourites) : ViewModel() {
    internal val state: StateFlow<LiveRadioCardState> = combine(
        player.playerState.map { it.broadcast }.distinctUntilChanged(),
        favourites.stations.map { all -> all.take(NAMES).map { it.name } }.catch { emit(emptyList()) },
    ) { live, names -> LiveRadioCardState(live, names) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LiveRadioCardState())

    private companion object {
        const val NAMES = 3
    }
}

/**
 * Home's Live radio card, passed into Home as a slot like Your record: one card, dark in every theme, that opens the Live
 * radio page. It names the station that is on and its song, or the listener's own stations, or says what the page is.
 */
@Composable
fun LiveRadioSection(onOpen: () -> Unit, viewModel: LiveRadioCardViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LiveRadioCard(state, onOpen, Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 8.dp))
}

@Composable
internal fun LiveRadioCard(state: LiveRadioCardState, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val shape = MaterialTheme.shapes.large
    val live = state.live
    Box(
        modifier
            .fillMaxWidth()
            .shadow(StashElevation.Hero, shape, clip = false)
            .clip(shape)
            .clickable(onClickLabel = stringResource(R.string.live_radio_card_open), role = Role.Button, onClick = onOpen),
    ) {
        BlurredCoverBackdrop(model = null, modifier = Modifier.matchParentSize())
        Row(
            Modifier.fillMaxWidth().heightIn(min = 148.dp).padding(horizontal = 20.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioSignalGlyph(tint = Color.White.copy(alpha = 0.92f), size = 88.dp)
            Spacer(Modifier.width(18.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.live_radio_title),
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.78f),
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    live?.station ?: stringResource(R.string.live_radio_card_headline),
                    style = MaterialTheme.typography.titleLarge.copy(fontFamily = SpaceGrotesk, fontWeight = FontWeight.Bold, lineHeight = 26.sp),
                    color = Color.White,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    when {
                        live != null && live.failed -> stringResource(R.string.live_radio_failed)
                        live != null -> live.nowPlaying ?: stringResource(R.string.live_radio_no_song)
                        state.favourites.isNotEmpty() ->
                            stringResource(R.string.live_radio_card_favourites, state.favourites.joinToString(", "))
                        else -> stringResource(R.string.live_radio_card_line)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.86f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
