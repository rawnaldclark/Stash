package com.stash.feature.library.madeforyou

import android.content.res.Resources
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Loop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.stash.core.data.madeforyou.Pick
import com.stash.core.data.madeforyou.Version
import com.stash.feature.library.R
import com.stash.feature.library.mixbuilder.Pill
import com.stash.feature.library.mixbuilder.PlayButton
import com.stash.feature.library.mixbuilder.pillGap
import com.stash.feature.library.record.Chip
import com.stash.feature.library.record.Ink
import com.stash.feature.library.record.Kick
import com.stash.feature.library.record.LARGE_TEXT
import com.stash.feature.library.record.Paper
import com.stash.feature.library.record.RecordPlace
import com.stash.feature.library.record.Sleeve
import com.stash.feature.library.record.Soft
import com.stash.feature.library.record.SongLine
import com.stash.feature.library.record.paper
import com.stash.feature.library.record.placeFor
import com.stash.feature.library.record.question
import com.stash.feature.library.record.rememberTalkBack
import com.stash.feature.library.record.small
import com.stash.feature.library.record.textScale
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.core.ui.components.tvFocusRingOf
import com.stash.core.ui.components.tvInnerButtons
import com.stash.core.ui.components.tvOverPage
import com.stash.core.ui.components.tvPage

private val CHANGES = listOf(R.string.madeforyou_change_longer, R.string.madeforyou_change_more_new, R.string.madeforyou_change_only_mine, R.string.madeforyou_change_slower_end)

/** The sleeve on a playlist's page, for a screen this wide. */
private fun sleeveSize(width: Dp): Dp = (width * .5f).coerceIn(150.dp, 220.dp)

/** How far down the page the sleeve's middle is. */
private fun sleeveMiddle(sleeve: Dp): Dp = sleeve / 2 + 88.dp

/** A playlist's record: half out of its sleeve, with the face on the half that shows. The sleeve is on the page, in front of it. */
internal fun sleevedPlace(width: Dp, height: Dp): RecordPlace {
    val sleeve = sleeveSize(width)
    val size = placeFor(width, height, 0.dp).size
    return RecordPlace(size = size, center = sleeveMiddle(sleeve), scale = sleeve * 1.03f / size, words = sleeveMiddle(sleeve) + sleeve / 2 + 28.dp, shift = sleeve * .4f)
}

/** A playlist Stash Bot made: its name, what it says about it, every song with its reason, and what to change. */
@Composable
internal fun PlaylistPane(state: MadeForYouUiState, actions: BotActions, list: LazyListState, width: Dp, words: Dp, onOpenHome: () -> Unit) {
    val version = state.version ?: return
    val rows = state.rowKeys
    val talkBack = rememberTalkBack()
    // The last song scrolls clear of the bar, however tall large text makes it.
    var bar by remember { mutableIntStateOf(0) }
    val page = remember { FocusRequester() }
    Box(Modifier.fillMaxSize()) {
        val under = with(LocalDensity.current) { bar.toDp() }.coerceAtLeast(190.dp)
        LazyColumn(Modifier.fillMaxSize().tvPage(page), state = list, contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = under)) {
            item(key = "head") { Head(state, version, actions, width, words, onOpenHome) }
            itemsIndexed(version.picks, key = { i, _ -> rows[i] }) { _, pick -> SongRow(pick, state, version, actions, talkBack, Modifier.animateItem()) }
        }
        ChangeBar(state, actions, Modifier.align(Alignment.BottomCenter).tvOverPage(page, FocusDirection.Up, pageFirst = false).onSizeChanged { bar = it.height })
    }
}

@Composable
private fun Head(state: MadeForYouUiState, version: Version, actions: BotActions, width: Dp, words: Dp, onOpenHome: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        val sleeve = sleeveSize(width)
        Box(Modifier.fillMaxWidth().height(words), contentAlignment = Alignment.TopCenter) {
            Sleeve(version.picks.firstNotNullOfOrNull { it.art }, sleeve, Modifier.offset(x = -sleeve * .3f, y = sleeveMiddle(sleeve) - sleeve / 2))
        }
        Text(version.name, style = question(32), color = Paper, textAlign = TextAlign.Center, modifier = Modifier.semantics { heading() })
        val resources = LocalResources.current
        val fresh = version.picks.count { it.isNew }
        Text(
            listOfNotNull(
                BotSession.songs(version.picks.size, resources), span(version.picks.size, resources),
                resources.getQuantityString(R.plurals.record_new_to_you, fresh, fresh).takeIf { fresh > 0 },
            ).joinToString(" · "),
            style = small(), color = Soft, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp),
        )
        Row(Modifier.padding(top = 18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(pillGap())) {
            Pill(stringResource(if (state.saving) R.string.madeforyou_saving else if (state.saved) R.string.madeforyou_saved else R.string.madeforyou_save), enabled = !state.saving && !state.saved, onClick = actions::keep)
            PlayButton(playing = false) { actions.play() }
            Pill(stringResource(R.string.record_shuffle)) { actions.play(shuffled = true) }
        }
        FlowRow(Modifier.heightIn(min = 44.dp), horizontalArrangement = Arrangement.Center, itemVerticalAlignment = Alignment.CenterVertically) {
            if (state.saved) {
                Text(stringResource(R.string.madeforyou_saved_hint), style = small().copy(fontSize = 13.sp), color = Soft)
                Text(
                    stringResource(R.string.madeforyou_show_me), style = small().copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold), color = Paper,
                    modifier = Modifier.tvFocusRingAround(above = 0.dp).clickable(role = Role.Button, onClick = onOpenHome).padding(vertical = 12.dp),
                )
            }
        }
        if (version.note.isNotBlank()) {
            Text(version.note, style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp, lineHeight = 24.sp, letterSpacing = 0.sp), color = paper(0.9f), modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            if (!version.free) Kick(stringResource(R.string.madeforyou_opus_kick), Modifier.fillMaxWidth().padding(top = 6.dp))
        }
        if (version.did.isNotBlank()) WhatChanged(version, canUndo = state.at > 0, onUndo = actions::undo)
        Spacer(Modifier.height(12.dp))
    }
}

/** What the last change did, how many songs of the list below it put there, and the way back. */
@Composable
private fun WhatChanged(version: Version, canUndo: Boolean, onUndo: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 16.dp).clip(RoundedCornerShape(18.dp)).background(paper(.10f)).padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
            markedWords(version, LocalResources.current)?.let { Text(it, style = small().copy(fontWeight = FontWeight.SemiBold), color = Paper) }
            Text(version.did, style = small().copy(fontSize = 13.sp, lineHeight = 18.sp), color = paper(0.8f))
        }
        if (canUndo) {
            Box(Modifier.heightIn(min = 48.dp).tvFocusRing(RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp)).clickable(role = Role.Button, onClick = onUndo).padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.madeforyou_undo), style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = Paper)
            }
        }
    }
}

/** "4 songs came in, marked below", or null when the change put in none. */
internal fun markedWords(version: Version, resources: Resources): String? {
    val n = version.picks.count { it.key in version.marks }
    return if (n == 0) null else resources.getQuantityString(R.plurals.madeforyou_came_in, n, n)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SongRow(pick: Pick, state: MadeForYouUiState, version: Version, actions: BotActions, talkBack: () -> Boolean, modifier: Modifier) {
    SongLine(
        title = pick.title, artist = if (pick.isNew) stringResource(R.string.madeforyou_artist_new, pick.artist) else pick.artist, art = pick.art, why = pick.why, marked = pick.key in version.marks,
        modifier = modifier.tvInnerButtons().tvFocusRing().combinedClickable(onClick = { actions.play(from = pick) }, onLongClickLabel = stringResource(R.string.madeforyou_cd_more_for, pick.title), onLongClick = { actions.openMenu(pick) }),
    ) {
        Row {
            // One button through the whole swap: TalkBack stays on it, and hears what came once its name says so.
            val swapping = state.swapping == pick.key
            RowIcon(
                Icons.Filled.Loop, stringResource(if (swapping) R.string.madeforyou_cd_swapping else R.string.madeforyou_cd_swap, pick.title),
                enabled = state.swapping == null, busy = swapping, said = swapping || pick.key in version.marks,
            ) { actions.swap(pick) }
            // The same when the song goes: the next one comes to this button, and TalkBack hears which.
            RowIcon(Icons.Filled.Close, stringResource(R.string.madeforyou_cd_take_out, pick.title), said = state.movedUp == pick.key) { actions.drop(pick, stay = talkBack()) }
        }
    }
}

@Composable
private fun RowIcon(
    icon: ImageVector, label: String, enabled: Boolean = true,
    /** At work: a turning ring in the icon's place. */
    busy: Boolean = false,
    /** [label] is said when it changes. */
    said: Boolean = false,
    onClick: () -> Unit,
) {
    Box(
        Modifier.size(width = 42.dp, height = 48.dp).tvFocusRing(CircleShape).clip(CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label; if (said) liveRegion = LiveRegionMode.Polite },
        contentAlignment = Alignment.Center,
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(18.dp).clearAndSetSemantics {}, color = Paper, strokeWidth = 2.dp)
        else Icon(icon, null, tint = paper(0.66f), modifier = Modifier.size(20.dp))
    }
}

/** What to change about it: four things people ask for, and a line for anything else. */
@Composable
private fun ChangeBar(state: MadeForYouUiState, actions: BotActions, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().background(Brush.verticalGradient(0f to Color.Transparent, 0.26f to Ink.copy(alpha = 0.97f), 1f to Ink))
            .navigationBarsPadding().padding(top = 42.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.off) {
            // A saved playlist opens with Stash Bot off; one quiet row says what a change needs.
            FlowRow(
                Modifier.padding(horizontal = 16.dp).fillMaxWidth().heightIn(min = 64.dp).clip(RoundedCornerShape(32.dp)).background(Bar).padding(start = 20.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp), itemVerticalAlignment = Alignment.CenterVertically,
                maxItemsInEachRow = if (textScale() < LARGE_TEXT) 2 else 1,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.madeforyou_off_title), style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp), color = Paper)
                    Text(stringResource(R.string.madeforyou_off_body), style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp), color = Soft)
                }
                Box(
                    Modifier.heightIn(min = 44.dp).tvFocusRing(CircleShape).clip(CircleShape).background(Paper).clickable(role = Role.Button, onClick = actions::askToTurnOn).padding(horizontal = 20.dp),
                    contentAlignment = Alignment.Center,
                ) { Text(stringResource(R.string.madeforyou_turn_on_cta), style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold, fontSize = 15.sp), color = Ink) }
            }
            return@Column
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CHANGES.map { stringResource(it) }.forEach { c -> Chip(c) { if (!state.changing) actions.change(c) } }
        }
        val source = remember { MutableInteractionSource() }
        Row(
            Modifier.padding(horizontal = 16.dp).tvFocusRingOf(source, RoundedCornerShape(29.dp)).fillMaxWidth().heightIn(min = 58.dp).clip(RoundedCornerShape(29.dp)).background(Bar).padding(start = 20.dp, end = 7.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val style = MaterialTheme.typography.bodyLarge
            val hint = stringResource(R.string.madeforyou_ask_change_hint)
            val send = stringResource(R.string.madeforyou_cd_send)
            BasicTextField(
                value = state.draft, onValueChange = actions::setDraft, interactionSource = source, maxLines = 4, enabled = !state.changing, textStyle = style.copy(color = Paper), cursorBrush = SolidColor(Paper),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { actions.change(state.draft) }),
                modifier = Modifier.weight(1f).semantics { contentDescription = hint },
                decorationBox = { inner ->
                    Box {
                        if (state.draft.isEmpty()) Text(if (state.changing) stringResource(R.string.madeforyou_changing_it) else hint, style = style, color = paper(0.62f))
                        inner()
                    }
                },
            )
            Box(
                Modifier.size(44.dp).tvFocusRing(CircleShape).clip(CircleShape).background(if (state.draft.isBlank()) paper(.3f) else Paper)
                    .clickable(enabled = !state.changing && state.draft.isNotBlank(), role = Role.Button) { actions.change(state.draft) }.semantics { contentDescription = send },
                contentAlignment = Alignment.Center,
            ) {
                if (state.changing) CircularProgressIndicator(Modifier.size(18.dp), color = Ink, strokeWidth = 2.dp)
                else Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null, tint = Ink, modifier = Modifier.size(20.dp))
            }
        }
    }
}

private val Bar = Color(0xFF26262E)
