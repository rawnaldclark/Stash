package com.stash.feature.settings.shrink

import android.os.Build
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.stash.core.data.db.dao.ShrinkableTrack
import com.stash.core.ui.ambient.rememberReducedMotion
import com.stash.core.ui.components.StashModalBottomSheet
import com.stash.core.ui.components.StashSwitch
import com.stash.core.ui.components.bottomChromePadding
import com.stash.core.ui.components.sheetBarsFollow
import com.stash.core.ui.theme.SpaceGrotesk
import com.stash.core.ui.theme.StashTheme
import com.stash.core.ui.util.ArtSizeInterceptor
import com.stash.data.download.shrink.ShrinkLevel
import com.stash.data.download.shrink.ShrinkPlan
import com.stash.data.download.shrink.ShrinkRun
import com.stash.feature.settings.R
import com.stash.feature.settings.shortLabel
import kotlin.math.ceil

/**
 * Settings > Library & Storage > Shrink my library (the owner's pick A, "One list", 1 January 2027).
 *
 * Five levels, each a strip of the library's own covers as long as the library would still be. The one picked is large and
 * says what it does; the number on top is what it gives back. The button asks once, as there is no way back, and then the
 * page shows the songs' covers light up as they are done. It goes on when the page is left ([ShrinkRun]).
 */
@Composable
fun ShrinkLibraryScreen(
    onBack: () -> Unit,
    viewModel: ShrinkLibraryViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val runCovers by viewModel.runCovers.collectAsStateWithLifecycle()
    ShrinkLibraryPage(
        state = state,
        runCovers = runCovers,
        onBack = onBack,
        onPick = viewModel::pick,
        onShrink = viewModel::shrink,
        onPause = viewModel::pause,
        onCarryOn = viewModel::carryOn,
        onStop = viewModel::stop,
        onDone = viewModel::putAway,
    )
}

@Composable
internal fun ShrinkLibraryPage(
    state: ShrinkUiState,
    runCovers: Map<Long, String?>,
    onBack: () -> Unit,
    onPick: (ShrinkLevel) -> Unit,
    onShrink: (newDownloadsToo: Boolean) -> Unit,
    onPause: () -> Unit,
    onCarryOn: () -> Unit,
    onStop: () -> Unit,
    onDone: () -> Unit,
) {
    val run = state.run
    var asking by rememberSaveable { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        Glow(run?.songs?.firstOrNull()?.let { runCovers[it] } ?: state.plan?.songs?.firstOrNull()?.cover)
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) {
                    Icon(Icons.Rounded.ChevronLeft, stringResource(R.string.settings_back), tint = MaterialTheme.colorScheme.onSurface)
                }
                Text(
                    stringResource(R.string.shrink_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() },
                )
            }
            when {
                run != null -> RunPart(run, state.now, runCovers, onPause, onCarryOn, onStop, onDone)
                state.plans != null -> PickPart(state, onPick, onAsk = { asking = true })
                // A big library on a card takes a moment to read.
                else -> Box(Modifier.fillMaxSize().padding(bottom = bottomChromePadding()), Alignment.Center) { CircularProgressIndicator() }
            }
        }
    }
    val plan = state.plan
    if (asking && run == null && plan != null && plan.songs.isNotEmpty()) {
        AskSheet(
            plan = plan,
            offersNewDownloads = state.offersNewDownloads,
            onShrink = { newToo -> asking = false; onShrink(newToo) },
            onDismiss = { asking = false },
        )
    }
}

// ── Picking ─────────────────────────────────────────────────────────────────

@Composable
private fun PickPart(state: ShrinkUiState, onPick: (ShrinkLevel) -> Unit, onAsk: () -> Unit) {
    val plans = state.plans ?: return
    val plan = plans[state.level]
    val total = plans.libraryBytes
    // The strips are of the library's biggest songs, one cover to an album.
    val covers = remember(plans) {
        plans.levels.flatMap { it.songs }.distinctBy { it.id }.sortedByDescending { it.fileSizeBytes }.mapNotNull { it.cover }.distinct().take(STRIP_COVERS)
    }
    WithPinnedButton(
        button = {
            val n = plan.songs.size
            BigButton(
                text = if (n == 0) stringResource(R.string.shrink_nothing) else pluralStringResource(R.plurals.shrink_cta, n, n, sizeText(plan.freedBytes)),
                enabled = n > 0,
                onClick = onAsk,
            )
        },
    ) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                BigSize(plan.freedBytes, 72)
                Text(
                    if (plan.songs.isEmpty()) stringResource(R.string.shrink_now, sizeText(total))
                    else stringResource(R.string.shrink_now_after, sizeText(total), sizeText(total - plan.freedBytes)),
                    style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            Fan(plan.songs.take(3).map { it.cover })
        }
        Column(Modifier.padding(top = 16.dp).selectableGroup()) {
            ShrinkLevel.entries.forEach { level ->
                LevelRow(
                    plan = plans[level],
                    libraryBytes = total,
                    librarySongs = plans.songs,
                    covers = covers,
                    selected = level == state.level,
                    yourDac = level == state.dacLevel,
                    onPick = { onPick(level) },
                )
            }
        }
    }
}

@Composable
private fun LevelRow(
    plan: ShrinkPlan,
    libraryBytes: Long,
    librarySongs: Int,
    covers: List<String>,
    selected: Boolean,
    yourDac: Boolean,
    onPick: () -> Unit,
) {
    val still = rememberReducedMotion()
    val left = libraryBytes - plan.freedBytes
    val share = if (libraryBytes <= 0) 1f else (left.toFloat() / libraryBytes).coerceIn(0.02f, 1f)
    val height by animateDpAsState(if (selected) 52.dp else 16.dp, if (still) snap() else tween(MOVE_MS), label = "strip height")
    val dim by animateFloatAsState(if (selected) 1f else 0.55f, if (still) snap() else tween(MOVE_MS), label = "strip dim")
    val ink = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onPick)
            .padding(vertical = if (selected) 12.dp else 9.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val style = MaterialTheme.typography.titleMedium.copy(fontFamily = SpaceGrotesk, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, lineHeight = 22.sp)
            Text(stringResource(plan.level.labelRes), style = style, color = ink)
            if (yourDac) {
                Text(
                    stringResource(R.string.shrink_your_dac),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.background(MaterialTheme.colorScheme.primary, RoundedCornerShape(50)).padding(horizontal = 8.dp, vertical = 1.dp),
                )
            }
            Spacer(Modifier.weight(1f))
            Text(sizeText(left), style = style.copy(fontFeatureSettings = "tnum"), color = ink)
        }
        Strip(covers, share, height, Modifier.alpha(dim))
        if (selected) {
            Text(plan.note(librarySongs), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The covers in a row, as long as [share] of the page. */
@Composable
private fun Strip(covers: List<String>, share: Float, height: Dp, modifier: Modifier = Modifier) {
    BoxWithConstraints(Modifier.fillMaxWidth().height(height).clearAndSetSemantics {}) {
        val cell = if (height > 40.dp) 52.dp else 32.dp
        val count = ceil(maxWidth / cell).toInt()
        Row(
            modifier
                .fillMaxWidth(share)
                .height(height)
                .clip(RoundedCornerShape(if (height > 40.dp) 10.dp else 5.dp))
                .background(StashTheme.extendedColors.elevatedSurface),
        ) {
            // The row is cut off at its end, not squeezed.
            Box(Modifier.fillMaxWidth()) {
                for (i in 0 until count) {
                    if (covers.isNotEmpty()) Cover(covers[i % covers.size], Modifier.offset(x = cell * i).size(cell, height))
                }
            }
        }
    }
}

/** Three covers, the first in front. */
@Composable
private fun Fan(covers: List<String?>) {
    Box(Modifier.size(118.dp, 112.dp).clearAndSetSemantics {}) {
        covers.indices.reversed().forEach { i ->
            Cover(
                covers[i],
                Modifier
                    .offset(x = (17 * i).dp, y = FAN_TOP[i])
                    .alpha(FAN_DIM[i])
                    .shadow(8.dp, RoundedCornerShape(12.dp))
                    .size(84.dp)
                    .clip(RoundedCornerShape(12.dp)),
            )
        }
    }
}

// ── Asking ──────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AskSheet(plan: ShrinkPlan, offersNewDownloads: Boolean, onShrink: (Boolean) -> Unit, onDismiss: () -> Unit) {
    val n = plan.songs.size
    var newToo by rememberSaveable { mutableStateOf(true) }
    val surface = StashTheme.extendedColors.elevatedSurface
    StashModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = surface,
        properties = sheetBarsFollow(surface),
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            val pile = remember(plan) { plan.songs.mapNotNull { it.cover }.distinct().take(7) }
            if (pile.isNotEmpty()) {
                Box(Modifier.fillMaxWidth().height(58.dp).clearAndSetSemantics {}) {
                    pile.forEachIndexed { i, cover ->
                        Box(Modifier.offset(x = 44.dp * i - 3.dp, y = (-3).dp).background(surface, RoundedCornerShape(13.dp)).padding(3.dp)) {
                            Cover(cover, Modifier.size(58.dp).clip(RoundedCornerShape(10.dp)))
                        }
                    }
                }
            }
            Column {
                Text(
                    pluralStringResource(R.plurals.shrink_ask_title, n, n),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    pluralStringResource(R.plurals.shrink_ask_line, n, stringResource(plan.level.becomesRes), sizeText(plan.fromBytes), sizeText(plan.toBytes)),
                    style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Fact(Icons.Rounded.Check, stringResource(R.string.shrink_ask_checked))
                Fact(Icons.Rounded.Check, stringResource(R.string.shrink_ask_yours))
                Fact(Icons.Outlined.Info, stringResource(R.string.shrink_ask_no_undo))
            }
            if (offersNewDownloads) {
                Column {
                    HorizontalDivider(color = StashTheme.extendedColors.glassBorderBright)
                    Row(
                        Modifier.fillMaxWidth().toggleable(newToo, role = Role.Switch, onValueChange = { newToo = it }).padding(vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.shrink_new_title), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                            Text(plan.level.newDownloadsNote(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        StashSwitch(checked = newToo, onCheckedChange = null)
                    }
                    HorizontalDivider(color = StashTheme.extendedColors.glassBorderBright)
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BigButton(pluralStringResource(R.plurals.shrink_go, n, n), onClick = { onShrink(newToo && offersNewDownloads) })
                TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.shrink_not_now), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun Fact(icon: ImageVector, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 1.dp).size(18.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ── Running and done ────────────────────────────────────────────────────────

@Composable
private fun RunPart(
    run: ShrinkRun,
    now: String?,
    covers: Map<Long, String?>,
    onPause: () -> Unit,
    onCarryOn: () -> Unit,
    onStop: () -> Unit,
    onDone: () -> Unit,
) {
    val done = run.phase == ShrinkRun.Phase.DONE
    WithPinnedButton(
        button = {
            if (done) {
                BigButton(stringResource(R.string.shrink_done), onClick = onDone)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    val paused = run.phase == ShrinkRun.Phase.PAUSED
                    BigButton(
                        stringResource(if (paused) R.string.shrink_carry_on else R.string.shrink_pause),
                        modifier = Modifier.weight(1f),
                        onClick = if (paused) onCarryOn else onPause,
                    )
                    OutlinedButton(
                        onClick = onStop,
                        modifier = Modifier.widthIn(min = 112.dp).heightIn(min = 56.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.24f)),
                        colors = ButtonDefaults.outlinedButtonColors(containerColor = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onSurface),
                    ) { Text(stringResource(R.string.shrink_stop), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium)) }
                }
            }
        },
    ) {
        BigSize(run.freedBytes, 64, Modifier.padding(top = 8.dp))
        Text(
            run.line(now),
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
        Wall(run, covers, Modifier.padding(top = 24.dp))
    }
}

/** The run's covers, lit one by one as their songs are done. A big run shows every so many-th. */
@Composable
private fun Wall(run: ShrinkRun, covers: Map<Long, String?>, modifier: Modifier = Modifier) {
    val still = rememberReducedMotion()
    val wall = remember(run.songs) { wallOf(run.songs.size) }
    val tiles = wall.size
    val columns = when {
        tiles <= 12 -> 4
        tiles <= 40 -> 6
        tiles <= 110 -> 10
        else -> 17
    }
    val gap = if (tiles <= 40) 6.dp else if (tiles <= 110) 4.dp else 2.dp
    val corner = if (tiles <= 40) 8.dp else if (tiles <= 110) 5.dp else 2.dp
    BoxWithConstraints(modifier.fillMaxWidth().clearAndSetSemantics {}) {
        val side = ((maxWidth - gap * (columns - 1)) / columns).coerceAtMost(96.dp)
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            for (row in 0 until tiles step columns) {
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    for (tile in row until minOf(row + columns, tiles)) {
                        val place = wall[tile]
                        val id = run.songs[place]
                        val lit = place < run.done && id !in run.left
                        val light by animateFloatAsState(if (lit) 1f else 0.2f, if (still) snap() else tween(MOVE_MS), label = "cover")
                        Cover(
                            covers[id],
                            Modifier.size(side).alpha(light).scale(0.9f + 0.1f * (light - 0.2f) / 0.8f).clip(RoundedCornerShape(corner)),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ShrinkRun.line(now: String?): String = when (phase) {
    ShrinkRun.Phase.RUNNING ->
        if (now == null || done >= songs.size) stringResource(R.string.shrink_progress, done, songs.size)
        else stringResource(R.string.shrink_progress_song, done, songs.size, now)
    ShrinkRun.Phase.PAUSED -> stringResource(R.string.shrink_progress_paused, done, songs.size)
    ShrinkRun.Phase.DONE -> listOfNotNull(
        if (shrunk == 0) stringResource(R.string.shrink_done_none)
        else pluralStringResource(
            R.plurals.shrink_done_line, shrunk, shrunk, stringResource(level.becomesRes), sizeText(libraryBytes), sizeText(libraryBytes - freedBytes),
        ),
        left.size.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.shrink_done_left, it, it) },
        if (noRoom) stringResource(R.string.shrink_done_no_room) else null,
    ).joinToString(" ")
}

// ── Pieces ──────────────────────────────────────────────────────────────────

/** [content] scrolls; [button] stays where the thumb is, above the mini player, whatever the content's length. */
@Composable
private fun WithPinnedButton(button: @Composable () -> Unit, content: @Composable () -> Unit) {
    val ground = MaterialTheme.colorScheme.background
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            content()
            Spacer(Modifier.height(bottomChromePadding(extra = 112.dp)))
        }
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(0f to ground.copy(alpha = 0f), 0.44f to ground.copy(alpha = 0.92f), 1f to ground))
                    .padding(start = 20.dp, end = 20.dp, top = 40.dp, bottom = 12.dp),
            ) { button() }
            Spacer(Modifier.fillMaxWidth().height(bottomChromePadding()).background(ground))
        }
    }
}

@Composable
private fun BigButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().heightIn(min = 56.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.onSurface,
            contentColor = MaterialTheme.colorScheme.surface,
            disabledContainerColor = StashTheme.extendedColors.elevatedSurface,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) { Text(text, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)) }
}

/** "1.6" large, and "GB back" beside it: both smaller where there is no room for them ("126 MB back" next to covers). */
@Composable
private fun BigSize(bytes: Long, size: Int, modifier: Modifier = Modifier) {
    val (number, unit) = sizeParts(bytes)
    val back = stringResource(R.string.shrink_back, unit)
    val ink = TextStyle(fontFamily = SpaceGrotesk, color = MaterialTheme.colorScheme.onSurface)
    fun big(part: Float) = ink.copy(
        fontWeight = FontWeight.Bold, fontSize = (size * part).sp, lineHeight = size.sp, letterSpacing = (-2 * part).sp, fontFeatureSettings = "tnum",
    )
    fun small(part: Float) = ink.copy(fontWeight = FontWeight.SemiBold, fontSize = (24 * part).sp)
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(modifier.semantics(mergeDescendants = true) {}) {
        val room = constraints.maxWidth - with(LocalDensity.current) { 8.dp.roundToPx() }
        val wide = remember(number, back, room) {
            measurer.measure(number, big(1f), maxLines = 1).size.width + measurer.measure(back, small(1f), maxLines = 1).size.width
        }
        // A hair less than fits, as letters don't scale to the pixel.
        val part = if (wide <= room) 1f else (room * 0.98f / wide).coerceAtLeast(0.5f)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(number, style = big(part), maxLines = 1, softWrap = false, modifier = Modifier.alignByBaseline())
            Text(back, style = small(part), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis, modifier = Modifier.alignByBaseline())
        }
    }
}

@Composable
private fun Cover(model: String?, modifier: Modifier) {
    AsyncImage(
        model = model,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier.background(StashTheme.extendedColors.elevatedSurface),
    )
}

/**
 * The first song's cover as light behind the top of the page, and behind the status bar: the page itself starts below
 * that, so this reaches up out of it.
 */
@Composable
private fun Glow(cover: String?) {
    val ground = MaterialTheme.colorScheme.background
    val bar = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    Box(Modifier.offset(y = -bar).fillMaxWidth().height(356.dp).clearAndSetSemantics {}) {
        if (cover != null) {
            val context = LocalContext.current
            // Before Android 12 nothing blurs: a cover read this small is soft by itself when it is stretched.
            val blurs = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            val image = remember(context, cover) {
                ImageRequest.Builder(context).data(cover).size(if (blurs) 128 else 12).apply { extras[ArtSizeInterceptor.SkipSizing] = true }.build()
            }
            AsyncImage(image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().alpha(0.72f).blur(46.dp))
        }
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(0f to ground.copy(alpha = 0.2f), 0.53f to ground.copy(alpha = 0.5f), 1f to ground),
            ),
        )
    }
}

private val ShrinkableTrack.cover: String? get() = albumArtPath ?: albumArtUrl

private val ShrinkLevel.labelRes: Int
    get() = when (this) {
        ShrinkLevel.KHZ_96 -> R.string.shrink_level_96
        ShrinkLevel.KHZ_48 -> R.string.shrink_level_48
        ShrinkLevel.CD -> R.string.shrink_level_cd
        ShrinkLevel.LIGHT -> R.string.shrink_level_light
        ShrinkLevel.OPUS -> R.string.shrink_level_opus
    }

/** What the songs are then, inside a sentence: "They become 24-bit / 48 kHz". */
private val ShrinkLevel.becomesRes: Int
    get() = when (this) {
        ShrinkLevel.KHZ_96 -> R.string.shrink_becomes_96
        ShrinkLevel.KHZ_48 -> R.string.shrink_becomes_48
        ShrinkLevel.CD -> R.string.shrink_becomes_cd
        ShrinkLevel.LIGHT -> R.string.shrink_becomes_light
        ShrinkLevel.OPUS -> R.string.shrink_becomes_opus
    }

@Composable
private fun ShrinkPlan.note(librarySongs: Int): String {
    val n = songs.size
    val all = n == librarySongs
    return when (level) {
        ShrinkLevel.KHZ_96, ShrinkLevel.KHZ_48 ->
            if (n == 0) stringResource(R.string.shrink_note_none_above) else pluralStringResource(R.plurals.shrink_note_khz, n, n)
        ShrinkLevel.CD ->
            if (n == 0) stringResource(R.string.shrink_note_none_above) else pluralStringResource(R.plurals.shrink_note_cd, n, n)
        ShrinkLevel.LIGHT ->
            if (n == 0) stringResource(R.string.shrink_note_none_left) else pluralStringResource(if (all) R.plurals.shrink_note_light_all else R.plurals.shrink_note_light, n, n)
        ShrinkLevel.OPUS ->
            if (n == 0) stringResource(R.string.shrink_note_none_left) else pluralStringResource(if (all) R.plurals.shrink_note_opus_all else R.plurals.shrink_note_opus, n, n)
    }
}

@Composable
private fun ShrinkLevel.newDownloadsNote(): String {
    val tier = tier
    return when {
        tier != null -> stringResource(R.string.shrink_new_tier, tier.shortLabel())
        this == ShrinkLevel.LIGHT -> stringResource(R.string.shrink_new_light)
        else -> stringResource(R.string.shrink_new_opus)
    }
}

/** The row in Library & Storage: what the page is for, or how far a run is. */
@Composable
internal fun shrinkRowSubtitle(run: ShrinkRun?): String = when (run?.phase) {
    null -> stringResource(R.string.shrink_row_desc)
    ShrinkRun.Phase.DONE -> stringResource(R.string.shrink_row_done, sizeText(run.freedBytes))
    ShrinkRun.Phase.PAUSED -> stringResource(R.string.shrink_progress_paused, run.done, run.songs.size)
    ShrinkRun.Phase.RUNNING -> stringResource(R.string.shrink_row_running, run.done, run.songs.size)
}

/** "1.6" and "GB", counted as the rest of Settings counts. */
internal fun sizeParts(bytes: Long): Pair<String, String> {
    if (bytes <= 0) return "0" to "MB" // what a run counts up from
    val units = listOf("KB", "MB", "GB", "TB")
    var size = bytes / 1024.0
    var unit = 0
    while (size >= 1024 && unit < units.lastIndex) {
        size /= 1024
        unit++
    }
    // Whole megabytes: a tenth of one is noise here.
    return (if (unit < 2) "%.0f" else "%.1f").format(size) to units[unit]
}

internal fun sizeText(bytes: Long): String = sizeParts(bytes).let { (number, unit) -> "$number $unit" }

private const val MOVE_MS = 300
private const val STRIP_COVERS = 24
private val FAN_TOP = listOf(26.dp, 12.dp, 0.dp)
private val FAN_DIM = listOf(1f, 0.8f, 0.55f)
