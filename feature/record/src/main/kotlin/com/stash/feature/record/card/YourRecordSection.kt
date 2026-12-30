package com.stash.feature.record.card

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.stash.core.ui.components.StashModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.stash.core.ui.components.buttons.Button
import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.buttons.TextButton
import com.stash.feature.record.R
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.stash.core.ui.components.BlurredCoverBackdrop
import com.stash.core.ui.theme.SpaceGrotesk
import com.stash.core.ui.theme.StashElevation
import com.stash.feature.record.imports.IMPORT_TYPES
import com.stash.feature.record.imports.ImportText

/**
 * Home's Your record card (stash-player HomeCard.svelte and RecordCard.svelte), passed into Home as a slot like Your
 * listening, so feature/home doesn't depend on this module. Dark in every theme, like Daily Discover: its label's cover
 * blurred under a scrim, or Stash's purple.
 *
 * - With an import, or [RecordCard.OWN_FOR_RECORD] plays of this phone's own: a preview of the record, in its own numbers. A
 *   disc out of a sleeve of the albums played most, its label the most played album's cover; the hours set large; since when
 *   and how many plays; the artist played most; the top artists' pictures in an overlapping row. The whole card opens the
 *   record ([onOpen]); a long press opens a small menu: Open your record, and Hide this card (Home's Your record section
 *   hidden, as Settings › Home layout does; the record's mixes stay on Home, in its place).
 * - An import on its way with its sheet closed: "Pressing your record" and how far it is, or "Ready to press" for a preview
 *   waiting; Open or Review brings the sheet back.
 * - An import that came to nothing: "Your import didn't finish", Try again (the files kept, read again) and a × that dismisses
 *   it, over whatever the card showed before.
 * - Before any of that: "Press your record" (an empty record out of a plain sleeve, the sources, Get started: the import
 *   sheet), or "Waiting for Spotify" once they asked for their data (Bring the zip, or How it works). A × hides it on this
 *   phone; Settings › Library & Storage brings it back.
 *
 * Composes to nothing until the history is read. Reads nothing when Home comes back: the card's numbers change only when the
 * history does ([RecordCardSource]).
 */
@Composable
fun YourRecordSection(
    onOpen: () -> Unit,
    viewModel: YourRecordViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val mixesOnHome by viewModel.mixesOnHome.collectAsStateWithLifecycle()
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    val s = state ?: return
    if (s == RecordCardState.Hidden) return
    Column(Modifier.fillMaxWidth()) {
        Spacer(Modifier.height(16.dp))
        val pad = Modifier.padding(horizontal = SidePadding)
        when (s) {
            is RecordCardState.Record -> RecordPreviewCard(s, onOpen, onMenu = { menuOpen = true }, modifier = pad)
            RecordCardState.Invite -> InviteCard(viewModel::openImport, viewModel::hideInvite, pad)
            is RecordCardState.Waiting -> WaitingCard(s.askedAt, viewModel::bring, viewModel::openImport, viewModel::hideInvite, pad)
            is RecordCardState.Importing -> PressingCard(
                title = stringResource(R.string.record_pressing_title),
                line = ImportText.progressLine(LocalContext.current.resources, s.progress),
                action = stringResource(R.string.record_pressing_open),
                onAction = viewModel::openImport,
                modifier = pad,
            )
            RecordCardState.Ready -> PressingCard(
                title = stringResource(R.string.record_ready_title),
                line = stringResource(R.string.record_ready_body),
                action = stringResource(R.string.record_ready_review),
                onAction = viewModel::openImport,
                modifier = pad,
            )
            RecordCardState.Unfinished -> PressingCard(
                title = stringResource(R.string.record_unfinished_title),
                line = stringResource(R.string.record_error_saving_body),
                action = stringResource(R.string.record_error_try_again),
                onAction = viewModel::retry,
                onHide = viewModel::dismissUnfinished,
                hideLabel = stringResource(R.string.record_unfinished_dismiss),
                modifier = pad,
            )
            RecordCardState.Hidden -> Unit
        }
    }
    // Only over the record itself: the import's cards have their own ×, or nothing to hide
    if (menuOpen && s is RecordCardState.Record) {
        val context = LocalContext.current
        val hidden = stringResource(if (mixesOnHome) R.string.record_card_hidden_keep_mixes else R.string.record_card_hidden)
        RecordCardMenu(
            mixesStay = mixesOnHome,
            onOpen = {
                menuOpen = false
                onOpen()
            },
            onHide = {
                menuOpen = false
                viewModel.hideCard()
                android.widget.Toast.makeText(context, hidden, android.widget.Toast.LENGTH_LONG).show()
            },
            onDismiss = { menuOpen = false },
        )
    }
}

/**
 * The record card's long press (Home's way: the Discover hero, a mix and a pinned playlist each long-press into a sheet):
 * Open your record, and Hide this card. "Hide", never "Remove": Settings › Your record › Remove your record deletes the
 * history, and this touches nothing of it. With [mixesStay] (the record's mixes are on Home) the hide row says they stay.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecordCardMenu(mixesStay: Boolean, onOpen: () -> Unit, onHide: () -> Unit, onDismiss: () -> Unit) {
    StashModalBottomSheet(
        tvScrolls = true,
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Text(
            text = stringResource(R.string.record_eyebrow),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 20.dp).padding(bottom = 8.dp).semantics { heading() },
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        MenuRow(Icons.AutoMirrored.Filled.ArrowForward, stringResource(R.string.record_open), onOpen)
        MenuRow(
            Icons.Filled.VisibilityOff,
            stringResource(if (mixesStay) R.string.record_card_hide_keep_mixes else R.string.record_card_hide),
            onHide,
        )
        Spacer(Modifier.height(12.dp))
    }
}

/** One row of [RecordCardMenu], as Home's sheets lay theirs out (its `MixActionRow`); the words wrap at a large font. */
@Composable
private fun MenuRow(icon: ImageVector, label: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(24.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
    }
}

/**
 * The card's frame: Daily Discover's family (the large shape, the hero's lift, a blurred cover under a scrim).
 *
 * With [spoken], the card is one thing to a screen reader: that announcement on the node TalkBack focuses (the clickable
 * one), with its role and [onClickLabel], and nothing of what's inside. It is set inside the click, not around the card:
 * Compose folds a node's semantics from the innermost modifier out, and a clearing one starts afresh, so outside it would
 * clear the click too. A merge instead would have moved the announcement and the role into child nodes, and TalkBack read
 * it, every line again, the faces' initials and "Button" (the rig's accessibility tree, 2026-10-26).
 *
 * With [onLongClick] too, the card long-presses (into its menu); TalkBack offers it as the node's long-press action, with
 * [onLongClickLabel], and the clearing inside it keeps that action as it keeps the click.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CardFrame(
    backdrop: String?,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
    spoken: String? = null,
    overlay: @Composable () -> Unit = {},
    content: @Composable RowScope.() -> Unit,
) {
    val shape = MaterialTheme.shapes.large
    Box(
        modifier
            .fillMaxWidth()
            .shadow(StashElevation.Hero, shape, clip = false)
            .clip(shape)
            .then(
                when {
                    onClick != null && onLongClick != null -> Modifier.combinedClickable(
                        onClickLabel = onClickLabel,
                        role = Role.Button,
                        onLongClickLabel = onLongClickLabel,
                        onLongClick = onLongClick,
                        onClick = onClick,
                    )
                    onClick != null -> Modifier.clickable(onClickLabel = onClickLabel, role = Role.Button, onClick = onClick)
                    else -> Modifier
                },
            )
            .then(if (spoken != null) Modifier.clearAndSetSemantics { contentDescription = spoken } else Modifier),
    ) {
        BlurredCoverBackdrop(model = backdrop, modifier = Modifier.matchParentSize())
        Row(
            modifier = Modifier.fillMaxWidth().padding(CardPadding),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
        overlay()
    }
}

@Composable
private fun RecordPreviewCard(s: RecordCardState.Record, onOpen: () -> Unit, onMenu: () -> Unit, modifier: Modifier = Modifier) {
    val view = s.view
    val label = s.albumArt.firstOrNull()
    val locale = LocalConfiguration.current.locales[0]
    val hours = RecordCard.hours(view.listenedMs)
    val hoursCount = hours.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    val hoursWord = pluralStringResource(R.plurals.record_hours, hoursCount)
    val plays = pluralStringResource(R.plurals.record_plays, view.plays, RecordCard.count(view.plays.toLong(), locale))
    val year = RecordCard.sinceYear(view)
    val line = if (year != null) stringResource(R.string.record_since, year, plays) else plays
    val eyebrow = stringResource(R.string.record_eyebrow)
    // The sentence for TalkBack; the card shows its label and the name on lines of their own
    val mostPlayed = view.topArtist?.let { stringResource(R.string.record_most_played, it) }
    // "Your record, 18 hours, since 2026, 333 plays. Most played: Radiohead.", then the role and "double-tap to open your
    // record" from the click label (CardFrame)
    val spoken = listOfNotNull(
        "$eyebrow, ${RecordCard.count(hours, locale)} $hoursWord, ${line.replace(" · ", ", ")}.",
        mostPlayed?.let { "$it." },
    ).joinToString(" ")
    CardFrame(
        backdrop = label,
        modifier = modifier,
        onClick = onOpen,
        onClickLabel = stringResource(R.string.record_open),
        onLongClick = onMenu,
        onLongClickLabel = stringResource(R.string.record_card_more),
        spoken = spoken,
    ) {
        // Beside the artwork while the words get at least RecordCardLayout.MinWordsWidth, more at a larger font; above them when
        // they wouldn't (a narrow phone, a large font or Display size), from the card's own width: never a name cut for room.
        BoxWithConstraints(Modifier.weight(1f)) {
            val artwork: @Composable () -> Unit = {
                RecordArtwork(
                    sleeve = view.albums.mapIndexed { i, a -> SleeveTile(seed = a.album, cover = s.albumArt.getOrNull(i)) },
                    label = label,
                    modifier = Modifier.clearAndSetSemantics { },
                )
            }
            val words: @Composable (Modifier) -> Unit = { m ->
                RecordWords(
                    eyebrow = eyebrow,
                    hours = RecordCard.count(hours, locale),
                    hoursWord = hoursWord,
                    line = line,
                    topArtist = view.topArtist,
                    modifier = m,
                    faces = if (view.artists.isEmpty()) null else { { Faces(view.artists, s.artistArt) } },
                )
            }
            if (RecordCardLayout.artOnTop(maxWidth, LocalDensity.current.fontScale)) {
                Column(Modifier.fillMaxWidth()) {
                    artwork()
                    Spacer(Modifier.height(RecordCardLayout.ArtGap))
                    words(Modifier.fillMaxWidth())
                }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    artwork()
                    Spacer(Modifier.width(RecordCardLayout.ArtGap))
                    words(Modifier.weight(1f))
                }
            }
        }
    }
}

/**
 * The card's words, none ever cut for room: the eyebrow; the hours, large, wrapping only between the number and its word
 * ("4,321" over "hours", never "hou…"); since when and how many plays, the plays under the year whole when both don't fit
 * ([RecordCardLayout.splitAtDot]); "Most played" small on a line of its own and the name under it, up to two lines (cut only
 * past two); then [faces], when there are any.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecordWords(
    eyebrow: String,
    hours: String,
    hoursWord: String,
    line: String,
    topArtist: String?,
    modifier: Modifier = Modifier,
    faces: (@Composable () -> Unit)? = null,
) {
    Column(modifier) {
        Text(eyebrow, style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.78f), maxLines = 1)
        Text(
            text = buildAnnotatedString {
                withStyle(SpanStyle(fontSize = 32.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.035).em, color = Color.White)) {
                    append(hours)
                }
                // The one place this line may wrap: the number's own separators never break it, and the word goes down whole
                append(" ")
                append(hoursWord)
            },
            style = MaterialTheme.typography.titleMedium.copy(fontFamily = SpaceGrotesk, lineHeight = 38.sp),
            color = Color.White.copy(alpha = 0.82f),
        )
        // "since 2016 ·" and "330,827 plays": side by side when they fit, the plays on the next line when they don't, and each
        // wrapping as text does when even it alone doesn't fit (a long word, a large font)
        val (since, plays) = RecordCardLayout.splitAtDot(line)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val lineStyle = MaterialTheme.typography.bodySmall
            val lineColor = Color.White.copy(alpha = 0.86f)
            Text(since, style = lineStyle, color = lineColor)
            if (plays != null) Text(plays, style = lineStyle, color = lineColor)
        }
        if (topArtist != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.record_most_played_label),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                color = Color.White.copy(alpha = 0.6f),
            )
            Text(
                topArtist,
                style = MaterialTheme.typography.titleSmall.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                color = Color.White,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (faces != null) {
            Spacer(Modifier.height(8.dp))
            faces()
        }
    }
}

/** The top artists' pictures, overlapping, the first on top; initials until a picture comes. */
@Composable
private fun Faces(artists: List<String>, pictures: List<String?>) {
    Row(horizontalArrangement = Arrangement.spacedBy((-8).dp)) {
        artists.forEachIndexed { i, name ->
            Box(
                Modifier
                    .zIndex((artists.size - i).toFloat())
                    .size(FaceSize)
                    .clip(CircleShape)
                    .border(2.dp, FaceRing, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Placeholder(name, Modifier.fillMaxSize())
                Text(RecordCard.initials(name), style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp), color = Color.White, maxLines = 1)
                pictures.getOrNull(i)?.let { url ->
                    AsyncImage(model = url, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                }
            }
        }
    }
}

/** The invitation's × (HomeCard.svelte's `rc-x`): hides it on this phone until Settings brings it back. [label]: what it does, spoken. */
@Composable
private fun HideButton(onHide: () -> Unit, label: String = stringResource(R.string.record_invite_hide)) {
    Box(Modifier.fillMaxWidth().padding(4.dp), contentAlignment = Alignment.TopEnd) {
        IconButton(onClick = onHide, modifier = Modifier.size(36.dp)) {
            Icon(
                Icons.Rounded.Close,
                contentDescription = label,
                tint = Color.White.copy(alpha = 0.72f),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * The sources that can come in, as small chips (HomeCard.svelte's `rc-chips`): Spotify's export, Last.fm, Stash's own plays.
 * A chip that doesn't fit goes to the next line whole: in a Row, a large font broke "Stash" into three lines on a Pixel 6 Pro.
 */
@Composable
private fun SourceChips() {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.clearAndSetSemantics { },
    ) {
        val names = listOf(R.string.record_source_spotify, R.string.record_source_lastfm, R.string.record_source_stash)
        for (name in names.map { stringResource(it) }) {
            Text(
                name,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                color = Color.White.copy(alpha = 0.82f),
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(Color.White.copy(alpha = 0.12f))
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
    }
}

/** The white pill the card's actions are (Daily Discover's family). */
@Composable
private fun CardButton(text: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color(0xFF111111)),
        contentPadding = PaddingValues(horizontal = 16.dp),
        modifier = Modifier.height(34.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp), maxLines = 1)
    }
}

/**
 * "Waiting for Spotify" (HomeCard.svelte, once they asked): when they asked, and the zip straight in when the email comes
 * (Bring the zip: the files picked go into the sheet), or the steps again (How it works). The × hides it as the invitation's does.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WaitingCard(askedAt: Long, onBring: (List<android.net.Uri>) -> Unit, onHow: () -> Unit, onHide: () -> Unit, modifier: Modifier = Modifier) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> onBring(uris) }
    val res = LocalContext.current.resources
    CardFrame(backdrop = null, modifier = modifier, overlay = { HideButton(onHide) }) {
        RecordArtwork(sleeve = null, label = null, modifier = Modifier.clearAndSetSemantics { })
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f).padding(end = 20.dp)) {
            val title = stringResource(R.string.record_waiting_title)
            val body = stringResource(R.string.record_waiting_body, ImportText.shortDate(res, askedAt))
            Text(stringResource(R.string.record_eyebrow), style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.78f), maxLines = 1)
            Text(
                title,
                style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, lineHeight = 24.sp),
                color = Color.White,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { contentDescription = "$title. $body" },
            )
            Spacer(Modifier.height(4.dp))
            Text(
                body,
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.78f),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clearAndSetSemantics { },
            )
            Spacer(Modifier.height(10.dp))
            FlowRow(verticalArrangement = Arrangement.spacedBy(2.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                CardButton(stringResource(R.string.record_waiting_bring)) { picker.launch(IMPORT_TYPES) }
                TextButton(onClick = onHow, contentPadding = PaddingValues(horizontal = 10.dp), modifier = Modifier.height(34.dp)) {
                    Text(stringResource(R.string.record_waiting_how), color = Color.White.copy(alpha = 0.86f), style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp), maxLines = 1)
                }
            }
        }
    }
}

/**
 * An import on its way with its sheet closed (HomeCard.svelte's busy card): the record being pressed, how far it is (or that
 * a preview waits), and the way back to it. With [onHide], a × too (an import that didn't finish, dismissed).
 */
@Composable
private fun PressingCard(
    title: String,
    line: String,
    action: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
    onHide: (() -> Unit)? = null,
    hideLabel: String = "",
) {
    CardFrame(backdrop = null, modifier = modifier, overlay = { if (onHide != null) HideButton(onHide, hideLabel) }) {
        RecordArtwork(sleeve = null, label = null, modifier = Modifier.clearAndSetSemantics { })
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f).padding(end = if (onHide != null) 20.dp else 0.dp)) {
            Text(stringResource(R.string.record_eyebrow), style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.78f), maxLines = 1)
            Text(
                title,
                style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, lineHeight = 24.sp),
                color = Color.White,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(4.dp))
            Text(
                line,
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.78f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            Spacer(Modifier.height(10.dp))
            CardButton(action, onAction)
        }
    }
}

/**
 * "Press your record": an empty record out of a plain sleeve, the sources that can come in (Spotify, Stash), Get started (the
 * import sheet), and the × that hides it.
 */
@Composable
private fun InviteCard(onOpen: () -> Unit, onHide: () -> Unit, modifier: Modifier = Modifier) {
    CardFrame(
        backdrop = null,
        modifier = modifier,
        overlay = { HideButton(onHide) },
    ) {
        RecordArtwork(sleeve = null, label = null, modifier = Modifier.clearAndSetSemantics { })
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f).padding(end = 20.dp)) {
            val title = stringResource(R.string.record_invite_title)
            val body = stringResource(R.string.record_invite_body)
            Text(
                title,
                style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, lineHeight = 24.sp),
                color = Color.White,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { contentDescription = "$title. $body" },
            )
            Spacer(Modifier.height(4.dp))
            Text(
                body,
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.78f),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clearAndSetSemantics { },
            )
            Spacer(Modifier.height(6.dp))
            SourceChips()
            Spacer(Modifier.height(10.dp))
            CardButton(stringResource(R.string.record_invite_start), onOpen)
        }
    }
}

private val SidePadding = 20.dp
private val CardPadding = 14.dp
private val FaceSize = 28.dp

/** The faces' ring: the card's dark, so each picture reads as its own (the web's rgb(13 11 22 / .85)). */
private val FaceRing = Color(0xD90D0B16)
