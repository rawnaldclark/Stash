package com.stash.feature.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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
import com.stash.core.data.madeforyou.MadePlaylistDeletes
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.supporter.SupporterRepository
import com.stash.core.ui.components.MadePlaylistCover
import com.stash.core.ui.components.CardRail
import com.stash.core.ui.components.DeleteMadePlaylistDialog
import com.stash.core.ui.components.HomeRailCardSize
import com.stash.core.ui.components.HomeRailCoverShape
import com.stash.core.ui.components.StashModalBottomSheet
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.icons.BotMood
import com.stash.core.ui.icons.StashBotFace
import com.stash.core.ui.theme.StashTheme
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import com.stash.core.ui.R as CoreUiR

/** One playlist saved from Opus, as Home shows it. */
data class OpusTile(val id: Long, val name: String, val songs: Int, val covers: List<String>)

/** What the rail shows: nothing for someone who is not a supporter and has saved none. */
data class OpusRailState(val show: Boolean = false, val tiles: List<OpusTile> = emptyList())

/** Home's "Picked by Opus" rail: the playlists saved from Opus, newest first, after a tile that starts a new one. */
@HiltViewModel
class OpusRailViewModel @Inject constructor(
    music: MusicRepository,
    supporter: SupporterRepository,
    private val deletes: MadePlaylistDeletes,
) : ViewModel() {
    val state: StateFlow<OpusRailState> =
        combine(music.getAllPlaylists().catch { emit(emptyList()) }, supporter.token) { playlists, token ->
            val tiles = playlists.filter { it.isActive && it.sourceId.startsWith(MadeForYou.SOURCE_PREFIX) }.sortedByDescending { it.id }
                .map { OpusTile(it.id, it.name, it.trackCount, it.artTileUrls) }
            OpusRailState(show = token != null || tiles.isNotEmpty(), tiles = tiles)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), OpusRailState())

    /** A playlist's menu is open: what its delete reaches is read now, so the question can say it. */
    fun menuOpened() {
        viewModelScope.launch { deletes.prepare() }
    }

    fun goesEverywhere(id: Long): Boolean = deletes.goesEverywhere(id)

    /** Deletes a playlist Stash Bot made, then [onDeleted]. */
    fun delete(id: Long, onDeleted: () -> Unit) {
        viewModelScope.launch { if (deletes.delete(id)) onDeleted() }
    }
}

/**
 * @param onPlay Plays a playlist's songs, from its menu (a press and hold on its card).
 * @param onShare Opens a playlist's share sheet, from the same menu.
 */
@Composable
fun OpusRail(
    onNew: () -> Unit,
    onOpen: (Long) -> Unit,
    onPlay: (Long) -> Unit = {},
    onShare: (Long) -> Unit = {},
    viewModel: OpusRailViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var menuFor by remember { mutableStateOf<OpusTile?>(null) }
    var deleting by remember { mutableStateOf<OpusTile?>(null) }
    val context = LocalContext.current
    if (!state.show) return
    CardRail(title = "Stash Bot", leading = { StashBotFace(BotMood.Idle, size = 28.dp) }) {
        item(key = "opus_new") {
            Tile(title = "New playlist", sub = "Ask, or let it choose", onClick = onNew) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.onBackground.copy(alpha = 0.08f)).border(1.dp, MaterialTheme.colorScheme.onBackground.copy(alpha = 0.16f), HomeRailCoverShape), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Add, contentDescription = null, tint = MaterialTheme.colorScheme.onBackground, modifier = Modifier.size(34.dp))
                }
            }
        }
        items(state.tiles, key = { it.id }) { tile ->
            Tile(title = tile.name, sub = if (tile.songs == 1) "1 song" else "${tile.songs} songs", onClick = { onOpen(tile.id) }, onLongPress = { viewModel.menuOpened(); menuFor = tile }) {
                // Its records in a pile on their own blurred colour: the same picture the playlist opens with.
                MadePlaylistCover(tile.covers, Modifier.fillMaxSize())
            }
        }
    }
    menuFor?.let { tile ->
        TileMenu(
            tile = tile,
            onOpen = { menuFor = null; onOpen(tile.id) },
            onPlay = { menuFor = null; onPlay(tile.id) },
            onShare = { menuFor = null; onShare(tile.id) },
            onDelete = { menuFor = null; deleting = tile },
            onDismiss = { menuFor = null },
        )
    }
    deleting?.let { tile ->
        val deleted = stringResource(R.string.home_msg_deleted, tile.name)
        DeleteMadePlaylistDialog(
            name = tile.name,
            everywhere = viewModel.goesEverywhere(tile.id),
            onDelete = {
                deleting = null
                viewModel.delete(tile.id) { android.widget.Toast.makeText(context, deleted, android.widget.Toast.LENGTH_SHORT).show() }
            },
            onDismiss = { deleting = null },
        )
    }
}

/** What a press and hold on a saved playlist's card opens, as Home's other cards do. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TileMenu(tile: OpusTile, onOpen: () -> Unit, onPlay: () -> Unit, onShare: () -> Unit, onDelete: () -> Unit, onDismiss: () -> Unit) {
    StashModalBottomSheet(tvScrolls = true, onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        Text(
            tile.name, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 8.dp),
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        MixActionRow(Icons.AutoMirrored.Filled.ArrowForward, stringResource(R.string.home_action_open), onOpen)
        MixActionRow(Icons.Filled.PlayArrow, stringResource(R.string.home_action_play_all), onPlay)
        MixActionRow(Icons.Filled.Share, stringResource(R.string.home_action_share_playlist), onShare)
        MixActionRow(Icons.Filled.Delete, stringResource(CoreUiR.string.made_playlist_delete), onDelete, tint = MaterialTheme.colorScheme.error)
        Spacer(Modifier.height(12.dp))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Tile(title: String, sub: String, onClick: () -> Unit, onLongPress: (() -> Unit)? = null, art: @Composable () -> Unit) {
    val more = if (onLongPress != null) stringResource(R.string.home_card_more, title) else null
    Column(
        Modifier.width(HomeRailCardSize).clip(RoundedCornerShape(12.dp))
            .tvFocusRing()
            .combinedClickable(role = Role.Button, onClick = onClick, onLongClickLabel = more, onLongClick = onLongPress),
    ) {
        Box(Modifier.size(HomeRailCardSize).clip(HomeRailCoverShape)) { art() }
        Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), color = MaterialTheme.colorScheme.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
        Text(sub, style = MaterialTheme.typography.bodySmall, color = StashTheme.extendedColors.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
