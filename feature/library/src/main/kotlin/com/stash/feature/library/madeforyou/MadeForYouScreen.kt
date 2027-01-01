package com.stash.feature.library.madeforyou

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Loop
import androidx.compose.material.icons.outlined.RemoveCircleOutline
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.model.Track
import com.stash.core.ui.ambient.rememberReducedMotion
import com.stash.core.ui.components.DeleteMadePlaylistDialog
import com.stash.core.ui.components.LocalMusicPages
import com.stash.core.ui.components.PlaylistInfo
import com.stash.core.ui.components.SaveToPlaylistSheet
import com.stash.core.ui.components.ShareTrackSheet
import com.stash.core.ui.components.SheetOptionRow
import com.stash.core.ui.components.StashMenuSheet
import com.stash.core.ui.components.TrackOptionsSheet
import com.stash.core.ui.components.record.BOT_LABEL
import com.stash.core.ui.components.record.MixRecord
import com.stash.core.ui.components.record.grooveBands
import com.stash.core.ui.components.record.rememberCoverTones
import com.stash.core.ui.components.record.rememberSongTones
import com.stash.core.ui.components.record.shade
import com.stash.core.ui.components.sheetBarsFollow
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvOverPage
import com.stash.core.ui.components.tvPage
import com.stash.core.ui.components.viewAlbumOf
import com.stash.core.ui.components.viewArtistOf
import com.stash.core.ui.icons.BotMood
import com.stash.core.ui.icons.StashBotFace
import com.stash.core.ui.theme.StashMotion
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.library.R
import com.stash.feature.library.record.ArtistRow
import com.stash.feature.library.record.Chip
import com.stash.feature.library.record.Dusk
import com.stash.feature.library.record.IconBtn
import com.stash.feature.library.record.Ink
import com.stash.feature.library.record.KeyboardMakesRoom
import com.stash.feature.library.record.LARGE_TEXT
import com.stash.feature.library.record.LeaveOutSheet
import com.stash.feature.library.record.OnStage
import com.stash.feature.library.record.Paper
import com.stash.feature.library.record.STAGE_MS
import com.stash.feature.library.record.Smoke
import com.stash.feature.library.record.StageEasing
import com.stash.feature.library.record.Veil
import com.stash.feature.library.record.Wash
import com.stash.feature.library.record.placeFor
import com.stash.feature.library.record.small
import com.stash.feature.library.record.textScale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * Stash Bot: playlists made from the listener's own listening. Say what you want, or let it choose; watch it work, or leave it to
 * it; then change the result by saying so, or swap a song yourself.
 *
 * One record goes through all of it, as in New mix: empty grooves under the question, a groove cut for each song it picks, and then
 * the playlist's own record half out of its sleeve. Stash Bot sits on the label.
 */
@Composable
fun MadeForYouScreen(onBack: () -> Unit, onOpenHome: () -> Unit = onBack, viewModel: MadeForYouViewModel = hiltViewModel()) {
    val bot = viewModel.session
    val state by bot.state.collectAsStateWithLifecycle()
    LifecycleStartEffect(viewModel) {
        viewModel.shown(true)
        onStopOrDispose { viewModel.shown(false) }
    }
    // From the playlist, back returns to what was asked before it leaves. From one being made it leaves, and the making goes on.
    val inner = (state.stage == Stage.Result && !state.opened) || (state.stage == Stage.Building && state.making.ready)
    val offered = (state.stage == Stage.Offer || state.stage == Stage.TurnOn) && state.offerFrom != null
    val back = {
        when {
            state.claim?.direct == true -> bot.leaveOffer()
            state.claim != null -> bot.closeClaim()
            offered -> bot.leaveOffer()
            inner -> bot.backToAsk()
            else -> onBack()
        }
    }
    BackHandler(enabled = state.claim != null || inner || offered, onBack = back)
    LaunchedEffect(state.gone) { if (state.gone) onBack() }
    LaunchedEffect(state.message) { if (state.message != null) { delay(6_000); bot.dismissMessage() } }

    val reduced = rememberReducedMotion()
    val pacer = remember(bot, state.stage == Stage.Building, reduced) { bot.pacer ?: Pacer(reduced).also { if (state.stage == Stage.Building) bot.pacer = it } }
    BotPage(state, bot, pacer, onBack = back, onOpenHome = onOpenHome)

    if (state.picking) PickerSheet(state, bot)
    SongMenus(state.menu, bot)
    state.deleteAsked?.let { DeleteMadePlaylistDialog(name = it.name, everywhere = it.everywhere, onDelete = bot::delete, onDismiss = bot::closeDelete) }
}

/** The record and what is under it, for whichever stage it is. */
@Composable
internal fun BotPage(state: MadeForYouUiState, actions: BotActions, pacer: Pacer, onBack: () -> Unit, onOpenHome: () -> Unit) {
    KeyboardMakesRoom()
    val stage = state.stage
    val story = remember(pacer) { MakingStage() }
    var leavingOut by rememberSaveable { mutableStateOf(false) }

    // The songs whose colors it wears: the playlist's, those chosen so far, or before that what it is to be built from.
    val picks = when (stage) {
        Stage.Result -> state.version?.picks.orEmpty()
        Stage.Building -> state.making.landed.take(story.slots)
        else -> emptyList()
    }
    val songTones = rememberSongTones(picks.map { it.art })
    val covers = remember(state.around, state.ask, state.openings, state.read) {
        (state.around.mapNotNull { it.image } + listOfNotNull(state.openings.firstOrNull { it.words == state.ask }?.cover) + state.read?.covers.orEmpty()).distinct().take(6)
    }
    val coverTones = rememberCoverTones(covers)
    val colors = remember(coverTones, covers) { covers.mapNotNull { coverTones[it] } }
    val grooves: List<Color?> = if (stage == Stage.Result || stage == Stage.Building) {
        val cut = songTones.mapIndexed { i, c -> c?.let { shade(it, i) } }
        cut + List((if (stage == Stage.Building) state.making.count - cut.size else 0).coerceAtLeast(0)) { null }
    } else {
        remember(colors, state.count, state.balance) {
            val lit = if (colors.isEmpty()) 0 else (state.count * state.balance.lit).roundToInt()
            grooveBands(colors, lit) + List<Color?>(state.count - lit) { null }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds().background(Ink)) {
        Wash(if (songTones.any { it != null }) songTones.filterNotNull().distinct().let { listOfNotNull(it.firstOrNull(), it.getOrNull(it.size / 2)) } else colors.take(2))
        Box(Modifier.fillMaxSize().imePadding()) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val width = maxWidth
                val text = textScale().coerceAtLeast(1f)
                val place = when (stage) {
                    Stage.Loading, Stage.Ask -> placeFor(width, maxHeight, askNeed(state, text))
                    Stage.Offer -> placeFor(width, maxHeight, 500.dp * text)
                    Stage.TurnOn -> placeFor(width, maxHeight, 640.dp, least = 142.dp)
                    Stage.Building -> placeFor(width, maxHeight, (if (story.docked) 500.dp else 330.dp) * text)
                    Stage.Result -> sleevedPlace(width, maxHeight)
                }
                val scroll = rememberScrollState()
                val list = rememberLazyListState()
                LaunchedEffect(stage) { if (stage != Stage.Result) scroll.scrollTo(0) else list.scrollToItem(0) }
                // The record goes up with the page.
                val scrolled = {
                    when (stage) {
                        Stage.Building, Stage.Loading -> 0f
                        Stage.Result -> if (list.firstVisibleItemIndex > 0) 10_000f else list.firstVisibleItemScrollOffset.toFloat()
                        else -> scroll.value.toFloat()
                    }
                }
                val aside = stage == Stage.Result
                OnStage(place, scrolled) { at ->
                    MixRecord(
                        grooves = grooves, feel = emptyList(), size = place.size, modifier = at, label = BOT_LABEL,
                        turning = !aside, turnSeconds = if (stage == Stage.Building) 9 else 18,
                    ) {
                        val mood = when {
                            stage == Stage.Building && story.full -> BotMood.Done
                            stage == Stage.Building -> BotMood.Thinking
                            else -> BotMood.Idle
                        }
                        StashBotFace(mood = mood, size = place.size * BOT_LABEL * .92f)
                    }
                }
                Dusk(place.words, alpha = if (aside) 0f else 1f)
                val words by animateDpAsState(place.words, tween(if (rememberReducedMotion()) 0 else STAGE_MS, easing = StageEasing), label = "words")
                val under = remember { FocusRequester() }
                AnimatedContent(
                    targetState = stage, label = "stage", modifier = Modifier.fillMaxSize().tvPage(under),
                    transitionSpec = { fadeIn(tween(StashMotion.SCREEN_SWAP_MS)) togetherWith fadeOut(tween(StashMotion.DUR_SHORT_MS)) },
                ) { shown ->
                    when (shown) {
                        Stage.Loading -> Box(Modifier.fillMaxSize())
                        Stage.Offer -> OfferPane(state, actions, words, scroll)
                        Stage.TurnOn -> TurnOnStashBot(busy = state.turningOn, words = words, scroll = scroll, onTurnOn = actions::turnOn, onNotNow = onBack)
                        Stage.Ask -> AskPane(state, actions, words, scroll, onLeaveOut = { leavingOut = true })
                        Stage.Building -> MakingPane(state, pacer, story, words, onOpen = actions::openPlaylist)
                        Stage.Result -> PlaylistPane(state, actions, list, width, place.words, onOpenHome)
                    }
                }
                Veil { (scrolled() / 260f).coerceIn(0f, 1f) }
                TopBar(state, actions, onBack, Modifier.tvOverPage(under, FocusDirection.Down))
                state.message?.let { m ->
                    Text(
                        m, style = MaterialTheme.typography.bodyMedium, color = Ink,
                        modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 62.dp, start = 20.dp, end = 20.dp)
                            .tvFocusRing(RoundedCornerShape(16.dp)).clip(RoundedCornerShape(16.dp)).background(Paper).clickable(onClick = actions::dismissMessage).semantics { liveRegion = LiveRegionMode.Polite }.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
            }
        }
    }
    if (leavingOut) {
        LeaveOutSheet(state.artists.map { ArtistRow(it.name, it.image) }, state.leaveOut, stringResource(R.string.record_leave_out_playlist), onToggle = actions::toggleLeaveOut) { leavingOut = false }
    }
}

/** How much of the record is lit before anything is made: the share that will be the listener's own songs. */
private val Balance.lit: Float get() = when (this) { Balance.Mine -> 1f; Balance.Blend -> .5f; Balance.New -> 0f }

@Composable
private fun TopBar(state: MadeForYouUiState, actions: BotActions, onBack: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().statusBarsPadding().padding(start = 8.dp, end = 12.dp, top = 6.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        IconBtn(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.library_back), onClick = onBack)
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            if (state.stage == Stage.Building && !state.making.ready) Chip(stringResource(R.string.madeforyou_stop), over = true, onClick = actions::backToAsk)
            // On the ask it stands on the button itself.
            state.allowance?.takeIf { state.stage == Stage.Result }?.let { a ->
                // Whole on one line where there is room, and on two between Back and the bin with large text.
                Box(Modifier.weight(1f, fill = false).heightIn(min = 36.dp).clip(RoundedCornerShape(18.dp)).background(Smoke).padding(horizontal = 13.dp, vertical = 4.dp), contentAlignment = Alignment.Center) {
                    Text(leftWords(a, LocalResources.current), style = small().copy(fontSize = 13.sp), color = Paper, textAlign = TextAlign.Center, maxLines = 2)
                }
            }
            // A supporter this phone doesn't know yet signs in here, in sight on every phone.
            if (state.free && state.stage == Stage.Ask) {
                val short = LocalConfiguration.current.screenWidthDp < 390 || textScale() >= LARGE_TEXT
                Chip(stringResource(if (short) R.string.madeforyou_signin_short else R.string.madeforyou_supporter_signin), over = true, onClick = actions::signInAsSupporter)
            }
            if (state.stage == Stage.Result && (state.saved || state.saving) && !state.changing) IconBtn(Icons.Filled.Delete, stringResource(R.string.madeforyou_cd_delete_playlist), onClick = actions::askDelete)
        }
    }
}

/** The app's song menu for a song of the playlist, and the sheets it opens (as History has them). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SongMenus(menu: SongMenu?, vm: BotSession) {
    var share by remember { mutableStateOf<Track?>(null) }
    var save by remember { mutableStateOf<Track?>(null) }
    val pages = LocalMusicPages.current
    menu?.let { m ->
        StashMenuSheet(
            onDismissRequest = vm::closeMenu,
            containerColor = StashTheme.extendedColors.elevatedSurface,
            properties = sheetBarsFollow(StashTheme.extendedColors.elevatedSurface),
        ) {
            TrackOptionsSheet(
                track = m.track,
                onPlayNext = { vm.playNext(it); vm.closeMenu() },
                onAddToQueue = { vm.addToQueue(it); vm.closeMenu() },
                onStartRadio = { vm.startRadio(it); vm.closeMenu() },
                onSaveToPlaylist = { save = it; vm.closeMenu() },
                onShare = { share = it; vm.closeMenu() },
                onViewAlbum = pages.viewAlbumOf { vm.closeMenu() },
                onViewArtist = pages.viewArtistOf { vm.closeMenu() },
                onDismiss = vm::closeMenu,
                extraOptions = {
                    SheetOptionRow(icon = Icons.Filled.Loop, label = stringResource(R.string.madeforyou_swap), onClick = { vm.swap(m.pick); vm.closeMenu() })
                    SheetOptionRow(icon = Icons.Outlined.RemoveCircleOutline, label = stringResource(R.string.madeforyou_take_out), onClick = { vm.drop(m.pick); vm.closeMenu() })
                },
            )
        }
    }
    share?.let { ShareTrackSheet(track = it, onDismiss = { share = null }) }
    save?.let { track ->
        val playlists by vm.pickable.collectAsStateWithLifecycle(emptyList())
        SaveToPlaylistSheet(
            playlists = playlists.map { PlaylistInfo(it.id, it.name, it.trackCount) },
            onSaveToPlaylist = { id -> vm.saveTo(track, id); save = null },
            onCreatePlaylist = { name -> vm.saveToNew(track, name); save = null },
            onDismiss = { save = null },
        )
    }
}
