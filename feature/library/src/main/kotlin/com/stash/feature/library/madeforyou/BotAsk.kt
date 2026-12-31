package com.stash.feature.library.madeforyou

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.stash.core.data.madeforyou.Allowance
import com.stash.core.data.madeforyou.Opening
import com.stash.core.data.madeforyou.OpeningKind
import com.stash.core.ui.components.StashModalBottomSheet
import com.stash.core.ui.components.sheetBarsFollow
import com.stash.feature.library.R
import com.stash.feature.library.record.Chip
import com.stash.feature.library.record.Cta
import com.stash.feature.library.record.Ink
import com.stash.feature.library.record.Kick
import com.stash.feature.library.record.Length
import com.stash.feature.library.record.Paper
import com.stash.feature.library.record.SearchBox
import com.stash.feature.library.record.Segments
import com.stash.feature.library.record.Sheet
import com.stash.feature.library.record.Sleeve
import com.stash.feature.library.record.Soft
import com.stash.feature.library.record.TickRow
import com.stash.feature.library.record.bleed
import com.stash.feature.library.record.leaveOutLabel
import com.stash.feature.library.record.paper
import com.stash.feature.library.record.question
import com.stash.feature.library.record.small
import com.stash.feature.library.record.textScale
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.core.ui.components.tvOverPage
import com.stash.core.ui.components.tvPage

/** The height the ask needs for its words and buttons, larger with large [text]; its record gets the rest, and grows when the openings go. */
internal fun askNeed(state: MadeForYouUiState, text: Float = 1f): Dp =
    (348.dp + OPENING * openingsShown(state).size + if (state.read?.thin == true) 64.dp else 0.dp) * text.coerceAtLeast(1f)

private val OPENING = 56.dp

/** The openings stand there until something is said: then the line is the listener's own. */
private fun openingsShown(state: MadeForYouUiState): List<Opening> = if (state.ask.isEmpty() && state.canMake) state.openings else emptyList()

/** What is set in a tray under the chips. */
private enum class Tray { Length, Balance }

/** The ask: one line in the listener's own words, three ways to start from what they play, and what to keep to in one row of chips. */
@Composable
internal fun AskPane(state: MadeForYouUiState, actions: BotActions, words: Dp, scroll: ScrollState, onLeaveOut: () -> Unit) {
    val page = remember { FocusRequester() }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().tvPage(page).verticalScroll(scroll).padding(horizontal = 16.dp)) {
            Spacer(Modifier.height(words))
            // A free playlist is not Opus's, so nothing on a free listener's screens says it is.
            Kick(stringResource(if (state.free) R.string.madeforyou_bot_kick_free else R.string.madeforyou_bot_kick_opus))
            Text(stringResource(R.string.madeforyou_ask_title), style = question(), color = Paper, modifier = Modifier.padding(top = 2.dp).semantics { heading() })
            Line(state.ask, actions::setAsk)
            openingsShown(state).forEach { o -> OpeningRow(o) { actions.setAsk(o.words) } }
            if (state.read?.thin == true) {
                val more = stringResource(R.string.madeforyou_thin_listening) + if (state.read.hasCloudSongs) stringResource(R.string.madeforyou_thin_cloud_note) else ""
                Text(more, style = small(), color = paper(0.9f), modifier = Modifier.padding(vertical = 8.dp))
            }
            Settings(state, actions, onLeaveOut)
            Spacer(Modifier.navigationBarsPadding().height(108.dp))
        }
        Box(
            Modifier.align(Alignment.BottomCenter).tvOverPage(page, FocusDirection.Up).fillMaxWidth().background(Brush.verticalGradient(0f to Color.Transparent, .42f to Ink.copy(alpha = .94f), 1f to Ink))
                .navigationBarsPadding().padding(start = 16.dp, end = 16.dp, top = 30.dp, bottom = 14.dp),
        ) {
            val resources = LocalResources.current
            val sub = listOfNotNull(stringResource(R.string.madeforyou_about_free, span(state.count, resources)), state.allowance?.let { leftWords(it, resources) })
            Cta(stringResource(if (state.surprise) R.string.madeforyou_surprise_title else R.string.madeforyou_make_it), enabled = state.canMake, sub = sub.joinToString(" · ")) { actions.make() }
        }
    }
}

/** The line to say it on. It grows with what is said; Done puts the keyboard away and sends nothing. */
@Composable
private fun Line(value: String, onChange: (String) -> Unit) {
    val focus = LocalFocusManager.current
    val label = stringResource(R.string.madeforyou_ask_cd)
    val clear = stringResource(R.string.madeforyou_cd_clear_line)
    val style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp)
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(
            value = value, onValueChange = onChange, textStyle = style.copy(color = Paper), cursorBrush = SolidColor(Paper), maxLines = 5,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
            modifier = Modifier.weight(1f).tvFocusRingAround(above = 0.dp).semantics { contentDescription = label },
            decorationBox = { inner ->
                Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) Text(stringResource(R.string.madeforyou_ask_hint), style = style, color = paper(0.55f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    inner()
                }
            },
        )
        if (value.isNotEmpty()) {
            Box(Modifier.size(48.dp).tvFocusRing(CircleShape).clip(CircleShape).clickable(role = Role.Button) { onChange("") }.semantics { contentDescription = clear }, contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Close, null, tint = Soft, modifier = Modifier.size(20.dp))
            }
        }
    }
}

/** A way to start, in the listener's words, with a cover of what it is about. A tap writes it on the line. */
@Composable
private fun OpeningRow(opening: Opening, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = OPENING).tvFocusRing(RoundedCornerShape(14.dp)).clip(RoundedCornerShape(14.dp)).clickable(role = Role.Button, onClick = onClick).padding(end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(13.dp),
    ) {
        Sleeve(opening.cover, 44.dp, corner = 7.dp, flat = true)
        Text(opening.words, style = MaterialTheme.typography.titleSmall.copy(fontSize = 16.sp, lineHeight = 21.sp, letterSpacing = 0.sp), color = Paper, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Settings(state: MadeForYouUiState, actions: BotActions, onLeaveOut: () -> Unit) {
    var tray by rememberSaveable { mutableStateOf<Tray?>(null) }
    fun open(t: Tray) { tray = if (tray == t) null else t }
    Row(Modifier.padding(top = 4.dp).bleed(16.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Chip(pluralStringResource(R.plurals.madeforyou_songs_count, state.count, state.count), open = tray == Tray.Length) { open(Tray.Length) }
        Chip(stringResource(state.balance.said), open = tray == Tray.Balance) { open(Tray.Balance) }
        val widest = 240.dp * textScale().coerceAtLeast(1f)
        Chip(aroundLabel(state.around, LocalResources.current), Modifier.widthIn(max = widest), onClick = actions::openPicker)
        Chip(leaveOutLabel(state.leaveOut, LocalResources.current), Modifier.widthIn(max = widest), onClick = onLeaveOut)
    }
    AnimatedVisibility(tray == Tray.Length) { Length(state.count, onFewer = actions::fewer, onMore = actions::more, modifier = Modifier.padding(top = 4.dp)) }
    AnimatedVisibility(tray == Tray.Balance) {
        Segments(Balance.entries.map { stringResource(it.labelRes) }, picked = state.balance.ordinal, onPick = { actions.setBalance(Balance.entries[it]) }, modifier = Modifier.padding(top = 8.dp))
    }
}

/** The balance as its chip says it. */
@get:StringRes
private val Balance.said: Int
    get() = when (this) {
        Balance.Mine -> R.string.madeforyou_balance_only_mine
        Balance.Blend -> R.string.madeforyou_balance_mine_and_new
        Balance.New -> R.string.madeforyou_balance_only_new
    }

/** What the "build around" chip says. */
private fun aroundLabel(around: List<Source>, resources: Resources): String = when (around.size) {
    0 -> resources.getString(R.string.madeforyou_around_add)
    1 -> resources.getString(R.string.madeforyou_around, around[0].name)
    else -> resources.getString(R.string.madeforyou_around_more, around[0].name, around.size - 1)
}

// ── Artists and playlists to build around ───────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PickerSheet(state: MadeForYouUiState, actions: BotActions) {
    StashModalBottomSheet(
        onDismissRequest = actions::closePicker, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Sheet, properties = sheetBarsFollow(Sheet),
    ) { PickerList(state, actions) }
}

@Composable
internal fun PickerList(state: MadeForYouUiState, actions: BotActions) {
    Column(Modifier.fillMaxWidth().fillMaxHeight(0.9f).imePadding().navigationBarsPadding()) {
        Text(stringResource(R.string.madeforyou_tray_around), style = question(26), color = Paper, modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 14.dp).semantics { heading() })
        SearchBox(state.query, actions::setQuery, stringResource(if (state.tab == 0) R.string.record_any_artist else R.string.madeforyou_picker_hint_playlist), Modifier.padding(horizontal = 16.dp))
        Row(Modifier.padding(start = 20.dp, top = 10.dp), horizontalArrangement = Arrangement.spacedBy(22.dp)) {
            listOf(R.string.madeforyou_picker_tab_artists, R.string.madeforyou_picker_tab_playlists).forEachIndexed { i, name ->
                val on = state.tab == i
                Column(
                    Modifier.tvFocusRingAround(above = 0.dp, color = Paper).clickable(interactionSource = null, indication = null, role = Role.Tab) { actions.setTab(i) }.semantics { selected = on }.heightIn(min = 48.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(stringResource(name), style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp, letterSpacing = 0.sp), color = if (on) Paper else paper(0.55f))
                    Box(Modifier.padding(top = 5.dp).width(24.dp).height(2.dp).background(if (on) Paper else Color.Transparent))
                }
            }
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
            state.typed?.let { t -> item(key = "typed") { PickRow(t.copy(sub = stringResource(R.string.madeforyou_picker_not_in_stash)), on = state.around.any { it.key == t.key }) { actions.toggle(t) } } }
            items(state.offered, key = { it.key }) { s -> PickRow(s, on = state.around.any { it.key == s.key }) { actions.toggle(s) } }
            if (state.offered.isEmpty() && state.typed == null) {
                item { Text(stringResource(if (state.tab == 0) R.string.madeforyou_picker_empty_artists else R.string.madeforyou_picker_empty_playlists), style = small(), color = Soft, modifier = Modifier.padding(16.dp)) }
            }
        }
        Box(Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 16.dp)) {
            Cta(if (state.around.isEmpty()) stringResource(R.string.mix_builder_done) else pluralStringResource(R.plurals.madeforyou_around_done, state.around.size, state.around.size), onClick = actions::closePicker)
        }
    }
}

@Composable
private fun PickRow(source: Source, on: Boolean, onClick: () -> Unit) = TickRow(source.name, source.sub, source.image, on, square = source.playlistId != null, onClick = onClick)

/** What an opening says. The words go to Stash Bot as the ask, in the listener's language. */
internal fun openingWords(kind: OpeningKind, genre: String, since: String, resources: Resources): String = when (kind) {
    OpeningKind.AfterMidnight -> resources.getString(R.string.madeforyou_open_midnight)
    OpeningKind.LikedNeverPlayed -> resources.getString(R.string.madeforyou_open_never_played)
    OpeningKind.Untouched -> resources.getString(R.string.madeforyou_open_untouched, genre, since)
    OpeningKind.LikedAndForgotten -> resources.getString(R.string.madeforyou_open_forgotten)
    OpeningKind.LikeOnRepeat -> resources.getString(R.string.madeforyou_open_on_repeat)
}

/** What is left of the listener's playlists: a week's free ones, or a supporter's month. */
internal fun leftWords(a: Allowance, resources: Resources): String =
    if (a.free) resources.getString(R.string.madeforyou_allowance_free_week, a.left, a.of) else resources.getString(R.string.madeforyou_allowance_month_left, a.left)

/** About how long [songs] songs run, at a little under four minutes each. */
internal fun span(songs: Int, resources: Resources): String {
    val m = (songs * 3.7f).toInt()
    return if (m >= 60) resources.getString(R.string.madeforyou_span_hours, m / 60, m % 60) else resources.getString(R.string.madeforyou_span_mins, m)
}
