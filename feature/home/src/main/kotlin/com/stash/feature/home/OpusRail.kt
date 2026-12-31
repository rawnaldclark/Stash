package com.stash.feature.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.stash.core.data.madeforyou.BotNow
import com.stash.core.data.madeforyou.BotRun
import com.stash.core.data.madeforyou.MadeForYou
import com.stash.core.data.madeforyou.MadePlaylistDeletes
import com.stash.core.data.prefs.StashBotPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.ui.components.MadePlaylistCover
import com.stash.core.ui.components.CardRail
import com.stash.core.ui.components.DeleteMadePlaylistDialog
import com.stash.core.ui.components.DiscoverHeroHeight
import com.stash.core.ui.components.HomeRailCardSize
import com.stash.core.ui.components.HomeRailCoverShape
import com.stash.core.ui.components.StashModalBottomSheet
import com.stash.core.ui.components.record.BOT_LABEL
import com.stash.core.ui.components.record.MixRecord
import com.stash.core.ui.components.record.grooveBands
import com.stash.core.ui.components.record.rememberCoverTones
import com.stash.core.ui.components.record.rememberSongTones
import com.stash.core.ui.components.record.shade
import com.stash.core.ui.components.tvFocusRingAround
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

/**
 * What Home shows of Stash Bot: a card that says what it does until there is a playlist of its, then a rail of them. [making]: it is
 * at work right now. Null [tiles] while the library is still being read, so the card never flashes before the rail. [unwanted]: turned
 * off in Settings, so there is no card; playlists it made stay.
 */
data class OpusRailState(val tiles: List<OpusTile>? = null, val making: BotNow? = null, val covers: List<String> = emptyList(), val unwanted: Boolean = false)

/** Stash Bot on Home: the playlists it made, newest first, after a tile that starts a new one. */
@HiltViewModel
class OpusRailViewModel @Inject constructor(
    music: MusicRepository,
    run: BotRun,
    bot: StashBotPreference,
    private val deletes: MadePlaylistDeletes,
) : ViewModel() {
    val state: StateFlow<OpusRailState> =
        combine(music.getAllPlaylists().catch { emit(emptyList()) }, run.now, bot.turnedOff) { playlists, now, off ->
            val tiles = playlists.filter { it.isActive && it.sourceId.startsWith(MadeForYou.SOURCE_PREFIX) }.sortedByDescending { it.id }
                .map { OpusTile(it.id, it.name, it.trackCount, it.artTileUrls) }
            // The card's record wears the colors of what the listener has.
            val covers = if (tiles.isNotEmpty()) emptyList() else playlists.asSequence().filter { it.isActive && it.trackCount > 0 }.flatMap { it.artTileUrls }.distinct().take(5).toList()
            OpusRailState(tiles = tiles, making = now, covers = covers, unwanted = off)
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
    val tiles = state.tiles ?: return
    val making = state.making
    if (tiles.isEmpty() && making == null) {
        if (!state.unwanted) StashBotCard(state.covers, onClick = onNew)
        return
    }
    CardRail(title = "Stash Bot", leading = { StashBotFace(BotMood.Idle, size = 28.dp) }) {
        item(key = "opus_new") {
            Tile(title = "New playlist", sub = "Ask, or let it choose", onClick = onNew) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.onBackground.copy(alpha = 0.08f)).border(1.dp, MaterialTheme.colorScheme.onBackground.copy(alpha = 0.16f), HomeRailCoverShape), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Add, contentDescription = null, tint = MaterialTheme.colorScheme.onBackground, modifier = Modifier.size(34.dp))
                }
            }
        }
        // What it is making now, a groove lit for each song so far. A tap goes to where it is made.
        if (making != null) item(key = "opus_making") {
            val sub = if (making.change) stringResource(R.string.home_bot_changing) else stringResource(R.string.home_bot_making, making.got, making.of)
            Tile(title = making.title, sub = sub, onClick = onNew) {
                Box(Modifier.fillMaxSize().background(Color(0xFF131318)), contentAlignment = Alignment.Center) { MakingRecord(making, HomeRailCardSize * .92f) }
            }
        }
        items(tiles, key = { it.id }) { tile ->
            Tile(title = tile.name, sub = if (tile.songs == 1) "1 song" else "${tile.songs} songs", onClick = { onOpen(tile.id) }, onLongPress = { viewModel.menuOpened(); menuFor = tile }) {
                // Its record half out of its sleeve: the same picture the playlist opens with.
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

/** The record of a playlist being made: lit as far as it is. It stands still; Home has no clocks running. */
@Composable
private fun MakingRecord(now: BotNow, size: Dp) {
    val tones = rememberSongTones(now.covers)
    val grooves = tones.mapIndexed { i, c -> c?.let { shade(it, i) } } + List<Color?>((now.of - tones.size).coerceAtLeast(0)) { null }
    MixRecord(grooves = grooves, feel = emptyList(), size = size, label = BOT_LABEL, animate = false) { StashBotFace(BotMood.Idle, size = size * BOT_LABEL * .9f) }
}

/** Stash Bot before its first playlist: its face on a record's label, and what it does, so nobody has to find it behind a plus. */
@Composable
private fun StashBotCard(covers: List<String>, onClick: () -> Unit) {
    val ink = MaterialTheme.colorScheme.onBackground
    val shape = MaterialTheme.shapes.large
    val tones = rememberCoverTones(covers)
    val grooves = remember(tones) { tones.values.toList().let { if (it.isEmpty()) List<Color?>(28) { null } else grooveBands(it, 14) + List<Color?>(14) { null } } }
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp).height(DiscoverHeroHeight).clip(shape).background(ink.copy(alpha = .06f)).border(1.dp, ink.copy(alpha = .1f), shape)
            .clickable(role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Bigger than the card, so it runs off its left, top and bottom; the label and the face are whole.
        Box(Modifier.width(124.dp).fillMaxHeight().clipToBounds(), contentAlignment = Alignment.Center) {
            MixRecord(grooves = grooves, feel = emptyList(), size = 158.dp, modifier = Modifier.offset(x = (-18).dp), label = BOT_LABEL, animate = false) {
                StashBotFace(BotMood.Idle, size = 54.dp)
            }
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(stringResource(R.string.home_bot_title), style = MaterialTheme.typography.titleLarge.copy(fontSize = 18.sp, lineHeight = 22.sp), color = ink, maxLines = 1)
            Text(
                stringResource(R.string.home_bot_text), style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp), color = ink.copy(alpha = .72f),
                maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp),
            )
        }
        Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null, tint = ink.copy(alpha = .8f), modifier = Modifier.padding(horizontal = 14.dp).size(20.dp))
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
        Modifier.width(HomeRailCardSize).tvFocusRingAround().clip(RoundedCornerShape(12.dp))
            .combinedClickable(role = Role.Button, onClick = onClick, onLongClickLabel = more, onLongClick = onLongPress),
    ) {
        Box(Modifier.size(HomeRailCardSize).clip(HomeRailCoverShape)) { art() }
        Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), color = MaterialTheme.colorScheme.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
        Text(sub, style = MaterialTheme.typography.bodySmall, color = StashTheme.extendedColors.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
