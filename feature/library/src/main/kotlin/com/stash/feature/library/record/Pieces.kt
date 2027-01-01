package com.stash.feature.library.record

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.stash.feature.library.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingOf

/** A cover as a record sleeve: square, slightly rounded, with a shadow unless [flat]. */
@Composable
internal fun Sleeve(model: String?, size: Dp, modifier: Modifier = Modifier, corner: Dp = 10.dp, flat: Boolean = false) {
    val shape = RoundedCornerShape(corner)
    Box(modifier.then(if (flat) Modifier else Modifier.shadow(if (size > 100.dp) 22.dp else 8.dp, shape)).size(size).clip(shape).background(Color(0xFF1B1B24))) {
        if (model != null) AsyncImage(model = model, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}

/** A question, or a playlist's name: the biggest words on the screen. */
@Composable
internal fun question(size: Int = 34): TextStyle =
    MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.Bold, fontSize = size.sp, lineHeight = (size * 1.14f).sp, letterSpacing = (-size * .02f).sp)

@Composable
internal fun small(): TextStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.sp)

/** How large the phone's text is set: 1 is the usual size, 2 the largest. */
@Composable
internal fun textScale(): Float = LocalDensity.current.fontScale

/** From this size on, what stands side by side goes under each other, so that no word is cut off. */
internal const val LARGE_TEXT = 1.3f

/** The one white button at the bottom, with what it will do under its name. */
@Composable
internal fun Cta(label: String, enabled: Boolean = true, busy: Boolean = false, sub: String? = null, onClick: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().heightIn(min = 62.dp).tvFocusRing(RoundedCornerShape(32.dp)).clip(RoundedCornerShape(32.dp)).background(if (enabled) Paper else paper(0.3f))
            .clickable(enabled = enabled && !busy, role = Role.Button, onClick = onClick).padding(horizontal = 22.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = Ink, strokeWidth = 2.dp)
        else Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, fontSize = 18.sp, lineHeight = 22.sp), color = Ink, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 17.sp, letterSpacing = 0.sp), color = Ink.copy(alpha = .72f), textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A line of its own weight over a question or a name: whose screen it is, or how far along. */
@Composable
internal fun Kick(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 13.sp, letterSpacing = 0.sp), color = Soft, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = modifier)
}

@Composable
internal fun TextLink(label: String, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().heightIn(min = 52.dp).tvFocusRing(RoundedCornerShape(26.dp)).clip(RoundedCornerShape(26.dp)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
        Text(label, style = MaterialTheme.typography.titleSmall, color = paper(0.86f), textAlign = TextAlign.Center)
    }
}

@Composable
internal fun IconBtn(icon: ImageVector, label: String, onClick: () -> Unit) {
    Box(Modifier.size(48.dp).tvFocusRing(CircleShape).clip(CircleShape).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, tint = Paper, modifier = Modifier.size(24.dp))
    }
}

/** A rounded chip: a pick to go back to, a setting ([open] while its tray is), a change to ask for. [over]: it lies on the record. */
@Composable
internal fun Chip(text: String, modifier: Modifier = Modifier, open: Boolean = false, quiet: Boolean = false, over: Boolean = false, height: Dp = 42.dp, onClick: () -> Unit) {
    // The touch area is 48 dp whatever the chip looks like.
    val source = remember { MutableInteractionSource() }
    Box(modifier.heightIn(min = 48.dp).clickable(interactionSource = source, indication = null, role = Role.Button, onClick = onClick).semantics { selected = open }, contentAlignment = Alignment.Center) {
        Box(
            Modifier.tvFocusRingOf(source, CircleShape).heightIn(min = height).clip(CircleShape).background(if (open) Paper else if (over) Smoke else if (quiet) paper(.10f) else paper(.14f)).padding(horizontal = 16.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 14.sp, letterSpacing = 0.sp),
                color = if (open) Ink else Paper, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Lets a sideways row run to the edges of the screen from inside a page's side padding of [by]. */
internal fun Modifier.bleed(by: Dp): Modifier = layout { measurable, constraints ->
    val extra = by.roundToPx() * 2
    val placed = measurable.measure(constraints.copy(minWidth = constraints.maxWidth + extra, maxWidth = constraints.maxWidth + extra))
    layout(constraints.maxWidth, placed.height) { placed.place(-by.roundToPx(), 0) }
}

/** One of a few answers, the picked one white. */
@Composable
internal fun Segments(labels: List<String>, picked: Int, onPick: (Int) -> Unit, modifier: Modifier = Modifier) {
    val box = modifier.fillMaxWidth().clip(RoundedCornerShape(25.dp)).background(paper(0.10f)).padding(3.dp)
    if (textScale() < LARGE_TEXT) Row(box, verticalAlignment = Alignment.CenterVertically) { Segment(labels, picked, onPick, Modifier.weight(1f)) }
    else Column(box) { Segment(labels, picked, onPick, Modifier.fillMaxWidth()) }
}

@Composable
private fun Segment(labels: List<String>, picked: Int, onPick: (Int) -> Unit, modifier: Modifier) {
    labels.forEachIndexed { i, label ->
        val on = i == picked
        Box(
            modifier.heightIn(min = 44.dp).tvFocusRing(RoundedCornerShape(22.dp)).clip(RoundedCornerShape(22.dp)).background(if (on) Paper else Color.Transparent)
                .clickable(role = Role.RadioButton) { onPick(i) }.semantics { selected = on },
            contentAlignment = Alignment.Center,
        ) {
            Text(label, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 14.sp, letterSpacing = 0.sp), color = if (on) Ink else Soft, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** How many songs: a round − and + with the number between them. */
@Composable
internal fun Length(songs: Int, onFewer: () -> Unit, onMore: () -> Unit, modifier: Modifier = Modifier) {
    @Composable fun Name(at: Modifier) = Text(stringResource(R.string.record_length), style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp), color = Soft, modifier = at)
    val large = textScale() >= LARGE_TEXT
    Column(modifier.fillMaxWidth()) {
        if (large) Name(Modifier)
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!large) Name(Modifier.weight(1f))
            Stepper(Icons.Filled.Remove, stringResource(R.string.record_cd_fewer), onStep = onFewer)
            // As wide for 9 songs as for 100, so the buttons stay where they are.
            Text(
                pluralStringResource(R.plurals.library_songs_count, songs, songs), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, fontSize = 18.sp), color = Paper,
                textAlign = TextAlign.Center, maxLines = 1, modifier = if (large) Modifier.weight(1f) else Modifier.width(104.dp * textScale()),
            )
            Stepper(Icons.Filled.Add, stringResource(R.string.record_cd_more), onStep = onMore)
        }
    }
}

/** A round − or +. Holding it keeps stepping. */
@Composable
private fun Stepper(icon: ImageVector, label: String, onStep: () -> Unit) {
    val step by rememberUpdatedState(onStep)
    val scope = rememberCoroutineScope()
    // Whether the hold already stepped: its release must not count as one more tap.
    val held = remember { booleanArrayOf(false) }
    Box(
        Modifier.size(48.dp).tvFocusRing(CircleShape).clip(CircleShape).background(paper(0.12f))
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    held[0] = false
                    val repeat = scope.launch { delay(420); while (true) { held[0] = true; step(); delay(90) } }
                    waitForUpOrCancellation()
                    repeat.cancel()
                }
            }
            .clickable(role = Role.Button, onClickLabel = label) { if (!held[0]) step() }
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = Paper, modifier = Modifier.size(18.dp))
    }
}

/** A song in a list on these screens: its cover, its name, the artist, a line on why it is there, and what can be done with it. */
@Composable
internal fun SongLine(
    title: String, artist: String, art: String?, modifier: Modifier = Modifier, why: String = "", isNew: Boolean = false,
    /** It came in with the last change. */
    marked: Boolean = false,
    actions: @Composable () -> Unit = {},
) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (marked) paper(.10f) else Color.Transparent).heightIn(min = 64.dp).padding(start = 4.dp, end = 0.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(13.dp),
    ) {
        Sleeve(art, 48.dp, corner = 7.dp, flat = true)
        val lines = if (textScale() < LARGE_TEXT) 1 else 2
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp, lineHeight = 20.sp, letterSpacing = 0.sp), color = Paper, maxLines = lines, overflow = TextOverflow.Ellipsis)
            Text(artist, style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 17.sp, letterSpacing = 0.sp), color = paper(.72f), maxLines = lines, overflow = TextOverflow.Ellipsis)
            if (why.isNotBlank()) Text(why, style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 17.sp, letterSpacing = 0.sp), color = paper(.62f))
        }
        if (isNew) {
            val newToYou = stringResource(R.string.record_cd_new)
            Text(
                stringResource(R.string.record_new), style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 11.sp, lineHeight = 16.sp, letterSpacing = 0.sp), color = Paper,
                modifier = Modifier.border(1.dp, paper(.5f), RoundedCornerShape(9.dp)).padding(horizontal = 8.dp, vertical = 1.dp).semantics { stateDescription = newToYou },
            )
        }
        actions()
    }
}
