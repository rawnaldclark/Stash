package com.stash.feature.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import coil3.compose.AsyncImage
import com.stash.core.data.madeforyou.MadeForYou
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.supporter.SupporterRepository
import com.stash.core.ui.components.BlurredCoverBackdrop
import com.stash.core.ui.components.CardRail
import com.stash.core.ui.components.HomeRailCardSize
import com.stash.core.ui.components.HomeRailCoverShape
import com.stash.core.ui.theme.StashTheme
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** One playlist saved from Opus, as Home shows it. */
data class OpusTile(val id: Long, val name: String, val songs: Int, val covers: List<String>)

/** What the rail shows: nothing for someone who is not a supporter and has saved none. */
data class OpusRailState(val show: Boolean = false, val tiles: List<OpusTile> = emptyList())

/** Home's "Picked by Opus" rail: the playlists saved from Opus, newest first, after a tile that starts a new one. */
@HiltViewModel
class OpusRailViewModel @Inject constructor(music: MusicRepository, supporter: SupporterRepository) : ViewModel() {
    val state: StateFlow<OpusRailState> =
        combine(music.getAllPlaylists().catch { emit(emptyList()) }, supporter.token) { playlists, token ->
            val tiles = playlists.filter { it.isActive && it.sourceId.startsWith(MadeForYou.SOURCE_PREFIX) }.sortedByDescending { it.id }
                .map { OpusTile(it.id, it.name, it.trackCount, it.artTileUrls) }
            OpusRailState(show = token != null || tiles.isNotEmpty(), tiles = tiles)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), OpusRailState())
}

@Composable
fun OpusRail(onNew: () -> Unit, onOpen: (Long) -> Unit, viewModel: OpusRailViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    if (!state.show) return
    CardRail(title = "Picked by Opus") {
        item(key = "opus_new") {
            Tile(title = "New playlist", sub = "Ask, or let it choose", onClick = onNew) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.onBackground.copy(alpha = 0.08f)).border(1.dp, MaterialTheme.colorScheme.onBackground.copy(alpha = 0.16f), HomeRailCoverShape), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Add, contentDescription = null, tint = MaterialTheme.colorScheme.onBackground, modifier = Modifier.size(34.dp))
                }
            }
        }
        items(state.tiles, key = { it.id }) { tile ->
            Tile(title = tile.name, sub = if (tile.songs == 1) "1 song" else "${tile.songs} songs", onClick = { onOpen(tile.id) }) {
                // Its records in a stack on their own blurred colour: the same picture the playlist opens with.
                BlurredCoverBackdrop(tile.covers.firstOrNull(), Modifier.fillMaxSize())
                Record(tile.covers.getOrNull(1), 56.dp, Modifier.offset(x = 9.dp, y = 34.dp).rotate(-10f))
                Record(tile.covers.getOrNull(2), 56.dp, Modifier.offset(x = 55.dp, y = 34.dp).rotate(9f))
                Record(tile.covers.getOrNull(0), 66.dp, Modifier.offset(x = 27.dp, y = 24.dp))
            }
        }
    }
}

@Composable
private fun Tile(title: String, sub: String, onClick: () -> Unit, art: @Composable () -> Unit) {
    Column(Modifier.width(HomeRailCardSize).clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onClick)) {
        Box(Modifier.size(HomeRailCardSize).clip(HomeRailCoverShape)) { art() }
        Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), color = MaterialTheme.colorScheme.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
        Text(sub, style = MaterialTheme.typography.bodySmall, color = StashTheme.extendedColors.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Record(model: String?, size: Dp, modifier: Modifier) {
    val shape = RoundedCornerShape(5.dp)
    Box(modifier.shadow(8.dp, shape).size(size).clip(shape).background(Color(0xFF1B1B24))) {
        if (model != null) AsyncImage(model = model, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}
