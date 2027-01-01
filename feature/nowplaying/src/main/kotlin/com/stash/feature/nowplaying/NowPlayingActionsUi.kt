package com.stash.feature.nowplaying

import android.content.res.Resources
import androidx.compose.animation.AnimatedContent
import androidx.compose.ui.platform.LocalResources
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.CloseFullscreen
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FindReplace
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.shape.CircleShape
import com.stash.core.ui.components.StashModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.stash.core.data.prefs.NowPlayingAction
import com.stash.core.data.prefs.TitleButton
import com.stash.core.ui.components.SheetOptionRow
import com.stash.core.ui.components.buttons.TextButton
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.icons.RadioSignal
import com.stash.core.ui.icons.RadioSignalGlyph

// ---------------------------------------------------------------------------
// How each action looks
// ---------------------------------------------------------------------------

/** The live facts an action's icon and label reflect. */
internal data class ActionVisualState(
    val radioActive: Boolean = false,
    val radioTuning: Boolean = false,
    val lyricsOpen: Boolean = false,
    val speed: Float = 1f,
    /** Tuning's reference (A4, Hz) as playback hears it; 440 is standard. */
    val tuningHz: Float = 440f,
    /** Tuning on the speed action ("A432", localized), or null at 440. */
    val tuningMark: String? = null,
    /** Start a session's words right now, from strings.xml: "Start a session", "Starting…", "Going live…"; empty only where no label shows. */
    val sessionLabel: String = "",
    val isDownloaded: Boolean = false,
    /** The speaker being connected to, while connecting. */
    val castConnectingTo: String? = null,
    /** The speaker playing, while casting. */
    val castingTo: String? = null,
    /**
     * The Play on action's words (Remote v2): "Play on", "Playing on Chrome on Windows", "Connecting to Living Room…". From
     * strings.xml, so the screen resolves them (`cast.playOnLine`); empty only where no label shows (the editor's icon).
     */
    val castLabel: String = "",
    /** The equalizer shapes what plays. */
    val eqOn: Boolean = false,
    /** View Artist's words, from strings.xml (`R.string.np_action_view_artist`); empty only where no label shows. */
    val viewArtistLabel: String = "",
) {
}

/** An action's icon and label right now; [active] tints it with the album accent. */
internal data class ActionVisual(val icon: ImageVector, val label: String, val active: Boolean = false)

/**
 * [pinned]: the visual for the top row rather than the ⋮ menu. They differ only for Download on
 * a downloaded track: the menu row offers "Remove download", the pinned slot just says
 * "Downloaded" (its tap is inert, see [isInertPinnedTap]).
 */
internal fun actionVisual(
    action: NowPlayingAction,
    s: ActionVisualState,
    resources: Resources,
    pinned: Boolean = false,
): ActionVisual = when (action) {
    // As a ⋮ row (pinned, the CastButton draws its own state). Both open the Play on sheet.
    NowPlayingAction.CAST -> ActionVisual(
        if (s.castingTo != null) Icons.Default.CastConnected else Icons.Default.Cast,
        s.castLabel,
        active = s.castingTo != null,
    )
    NowPlayingAction.RADIO -> ActionVisual(
        RadioSignal.Icon,
        resources.getString(
            when {
                s.radioTuning -> R.string.np_action_tuning_radio
                s.radioActive -> R.string.np_action_stop_radio
                else -> R.string.np_action_start_radio
            },
        ),
        active = s.radioActive || s.radioTuning,
    )
    NowPlayingAction.LYRICS -> ActionVisual(
        Icons.Default.Lyrics,
        resources.getString(if (s.lyricsOpen) R.string.np_action_hide_lyrics else R.string.np_action_lyrics),
        active = s.lyricsOpen,
    )
    NowPlayingAction.QUEUE -> ActionVisual(Icons.AutoMirrored.Filled.QueueMusic, resources.getString(R.string.np_queue_title))
    NowPlayingAction.LISTEN_TOGETHER -> ActionVisual(Icons.Default.Groups, s.sessionLabel)
    NowPlayingAction.SAVE_TO_PLAYLIST -> ActionVisual(Icons.Default.BookmarkBorder, resources.getString(R.string.np_action_save_to_playlist))
    NowPlayingAction.SHARE -> ActionVisual(Icons.Default.Share, resources.getString(R.string.np_action_share_song))
    NowPlayingAction.POST_TO_COMMUNITY -> ActionVisual(Icons.Default.Public, resources.getString(R.string.np_action_post_to_community))
    NowPlayingAction.VIEW_ALBUM -> ActionVisual(Icons.Default.Album, resources.getString(R.string.np_action_view_album))
    NowPlayingAction.VIEW_ARTIST -> ActionVisual(Icons.Default.Person, s.viewArtistLabel)
    // Shows the speed when it isn't 1x, and Tuning when it isn't 440 (both live in its sheet).
    NowPlayingAction.PLAYBACK_SPEED -> ActionVisual(
        Icons.Default.Speed,
        speedActionLabel(s.speed, s.tuningMark, resources),
        active = speedActionActive(s.speed, s.tuningHz),
    )
    // Opens the Sound sheet; tinted while the equalizer shapes the sound.
    NowPlayingAction.SOUND -> ActionVisual(Icons.Default.GraphicEq, resources.getString(R.string.np_action_equalizer), active = s.eqOn)
    // Opens the sheet with the streaming switches from Settings; the switches show their state.
    NowPlayingAction.STREAM_QUALITY -> ActionVisual(Icons.Default.HighQuality, resources.getString(R.string.np_quality_title))
    NowPlayingAction.DOWNLOAD -> ActionVisual(
        if (s.isDownloaded) Icons.Default.DownloadDone else Icons.Default.Download,
        resources.getString(
            when {
                !s.isDownloaded -> R.string.np_action_download
                pinned -> R.string.np_action_downloaded
                else -> R.string.np_action_remove_download
            },
        ),
    )
    NowPlayingAction.FLAG_WRONG_MATCH -> ActionVisual(Icons.Default.Flag, resources.getString(R.string.np_action_flag_wrong_match))
}

/**
 * The pin editor's name for an action: what it is, not its current state ("Radio", not "Stop radio"). Play on's is
 * `R.string.play_on_title`, View Artist's `R.string.np_action_view_artist` and Start a session's
 * `R.string.session_start` (the editor row reads them), so they have none here.
 */
internal fun editorLabel(action: NowPlayingAction, resources: Resources): String = when (action) {
    NowPlayingAction.CAST -> ""
    NowPlayingAction.VIEW_ARTIST -> ""
    NowPlayingAction.RADIO -> resources.getString(R.string.np_action_radio)
    NowPlayingAction.LYRICS -> resources.getString(R.string.np_action_lyrics)
    NowPlayingAction.QUEUE -> resources.getString(R.string.np_queue_title)
    NowPlayingAction.LISTEN_TOGETHER -> ""
    NowPlayingAction.SAVE_TO_PLAYLIST -> resources.getString(R.string.np_action_save_to_playlist)
    NowPlayingAction.SHARE -> resources.getString(R.string.np_action_share_song)
    NowPlayingAction.POST_TO_COMMUNITY -> resources.getString(R.string.np_action_post_to_community)
    NowPlayingAction.VIEW_ALBUM -> resources.getString(R.string.np_action_view_album)
    NowPlayingAction.PLAYBACK_SPEED -> resources.getString(R.string.np_action_playback_speed)
    NowPlayingAction.SOUND -> resources.getString(R.string.np_action_equalizer)
    NowPlayingAction.STREAM_QUALITY -> resources.getString(R.string.np_quality_title)
    NowPlayingAction.DOWNLOAD -> resources.getString(R.string.np_action_download)
    NowPlayingAction.FLAG_WRONG_MATCH -> resources.getString(R.string.np_action_flag_wrong_match)
}

// ---------------------------------------------------------------------------
// The top row
// ---------------------------------------------------------------------------

/**
 * Top row: Dismiss on the left; then Cast, the pinned actions, ⋮ (opens
 * [NowPlayingOptionsSheet]) and, when pinned, Queue at the far right.
 *
 * [fit] says what fits this screen ([fitTopRow]): slots are 48dp while the row
 * has room and share the width down to 44dp; pins with no room at all sit in
 * the ⋮ menu for now, so nothing is unreachable. A pinned Cast keeps its 48dp.
 *
 * @param castButton The Cast button as it was before pins (its own icon, connecting spinner and
 *   connected accent; opens the speaker sheet), drawn in a pinned Cast's slot.
 * @param isDownloading A download is in flight: its spinner replaces the
 *   Download pin, or ⋮ when Download isn't in the row, so it isn't a silent job.
 * @param fullArt Whether the full art layout is on, for its toggle left of ⋮; null for no toggle
 *   (no art to show).
 * @param onLongAction A long press on a pinned action; only Radio has one (Radio options).
 */
@Composable
internal fun NowPlayingTopBar(
    fit: TopRowFit,
    visualState: ActionVisualState,
    hasTrack: Boolean,
    isDownloading: Boolean,
    radioLock: Boolean,
    ink: Color,
    accent: Color,
    dismissDescription: String,
    onDismiss: () -> Unit,
    onMoreClick: () -> Unit,
    onAction: (NowPlayingAction) -> Unit,
    castButton: @Composable () -> Unit,
    dismissModifier: Modifier = Modifier,
    fullArt: Boolean? = null,
    onToggleFullArt: () -> Unit = {},
    onLongAction: (NowPlayingAction) -> Unit = {},
) {
    val slot = fit.slotDp.dp
    val row = fit.row
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TopBarIcon(Icons.Default.KeyboardArrowDown, dismissDescription, ink, slot, iconSize = 28.dp, onClick = onDismiss, modifier = dismissModifier)

        Spacer(modifier = Modifier.weight(1f))

        val resources = LocalResources.current
        if (!hasTrack) return@Row

        row.leading.forEach { action ->
            // A pinned Cast: the Cast button itself, with Material's full 48dp target.
            if (action == NowPlayingAction.CAST) {
                Box(Modifier.size(CAST_SLOT_DP.dp), contentAlignment = Alignment.Center) { castButton() }
                return@forEach
            }
            ActionSlot(action, actionVisual(action, visualState, resources, pinned = true), slot, ink, accent, isDownloading, visualState.radioTuning, radioLock, onAction, onLongAction)
        }

        // ⋮ — always present AND always tappable. While a download is in flight and Download is
        // not in the row, a thin ring turns around it so the job isn't silent. (A spinner used to
        // stand in for ⋮ itself, which hid every unpinned action — Save to Playlist, Share, Speed,
        // Flag… — until the file landed, or for the watchdog's 3 minutes when the job failed.)
        // Full art, on and off: the same button in the same place in both layouts, left of ⋮.
        if (fullArt != null) {
            TopBarIcon(
                if (fullArt) Icons.Default.CloseFullscreen else Icons.Default.OpenInFull,
                stringResource(if (fullArt) R.string.np_cd_standard_art else R.string.np_cd_full_art),
                ink,
                slot,
                iconSize = 22.dp,
                onClick = onToggleFullArt,
            )
        }

        val downloadingHere = isDownloading && NowPlayingAction.DOWNLOAD !in row.leading && NowPlayingAction.DOWNLOAD !in row.trailing
        Box(Modifier.size(slot), contentAlignment = Alignment.Center) {
            if (downloadingHere) {
                CircularProgressIndicator(modifier = Modifier.size(34.dp), strokeWidth = 1.5.dp, color = ink.copy(alpha = 0.6f))
            }
            TopBarIcon(
                Icons.Default.MoreVert,
                stringResource(if (downloadingHere) R.string.np_cd_more_actions_downloading else R.string.np_cd_more_actions),
                ink,
                slot,
                onClick = onMoreClick,
            )
        }

        row.trailing.forEach { action ->
            ActionSlot(action, actionVisual(action, visualState, resources, pinned = true), slot, ink, accent, isDownloading, visualState.radioTuning, radioLock, onAction, onLongAction)
        }
    }
}

/** One pinned action. Radio carries its radar sweep; Download its spinner. */
@Composable
private fun ActionSlot(
    action: NowPlayingAction,
    v: ActionVisual,
    slot: Dp,
    ink: Color,
    accent: Color,
    isDownloading: Boolean,
    radioTuning: Boolean,
    radioLock: Boolean,
    onAction: (NowPlayingAction) -> Unit,
    onLongAction: (NowPlayingAction) -> Unit,
) {
    // The toggle fades over 250 ms; the accent itself is taken as it is, so the album colour's own
    // crossfade isn't chased by a second tween every frame.
    val active by animateFloatAsState(if (v.active) 1f else 0f, tween(250), label = "pin-tint")
    val tint = lerp(ink, accent, active)
    when (action) {
        // The radar sweep spins around the Signal glyph while the station is being built (searching for
        // the signal); once it locks, the glyph just stays lit in the accent.
        NowPlayingAction.RADIO -> Box(Modifier.size(slot), contentAlignment = Alignment.Center) {
            com.stash.feature.nowplaying.ui.RadarSweep(
                tuning = radioTuning,
                lock = radioLock,
                color = accent,
                modifier = Modifier.matchParentSize(),
            )
            TopBarRadio(
                description = v.label,
                tint = tint,
                slot = slot,
                onLongClick = { if (!radioTuning) onLongAction(action) },
            ) { if (!radioTuning) onAction(action) }
        }
        NowPlayingAction.DOWNLOAD -> if (isDownloading) SlotSpinner(slot, ink) else {
            TopBarIcon(v.icon, v.label, tint, slot) { onAction(action) }
        }
        else -> TopBarIcon(v.icon, v.label, tint, slot) { onAction(action) }
    }
}

/** A borderless icon button of [slot] width, with Material's unbounded ripple. */
@Composable
private fun TopBarIcon(
    icon: ImageVector,
    description: String,
    tint: Color,
    slot: Dp,
    iconSize: Dp = 24.dp,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .size(slot)
            .tvFocusRing(CircleShape, tint.copy(alpha = 1f))
            .clickable(
                interactionSource = null,
                indication = ripple(bounded = false, radius = slot / 2),
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(imageVector = icon, contentDescription = description, tint = tint, modifier = Modifier.size(iconSize))
    }
}

/** The radio pin: [TopBarIcon]'s slot and ripple around the live Signal glyph. A long press is Radio options. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TopBarRadio(
    description: String,
    tint: Color,
    slot: Dp,
    onLongClick: () -> Unit,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(slot)
            .tvFocusRing(CircleShape, tint.copy(alpha = 1f))
            .combinedClickable(
                interactionSource = null,
                indication = ripple(bounded = false, radius = slot / 2),
                role = Role.Button,
                onLongClickLabel = stringResource(R.string.np_radio_options),
                onLongClick = onLongClick,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        RadioSignalGlyph(tint = tint, size = 24.dp, contentDescription = description)
    }
}

@Composable
private fun SlotSpinner(slot: Dp, ink: Color) {
    Box(modifier = Modifier.size(slot), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.5.dp, color = ink)
    }
}

// ---------------------------------------------------------------------------
// The ⋮ menu and its pin editor
// ---------------------------------------------------------------------------

/**
 * The ⋮ menu: the current track's actions that aren't pinned, and an Edit
 * mode that moves actions between the top row and this menu.
 *
 * Edit lists every action in two groups, "In the top bar" (in row order) and
 * "In this menu", each with a pin toggle; a tap moves the row between groups.
 * The row holds [NowPlayingAction.MAX_PINS]: at the cap, the empty pins dim,
 * the caption says why, and a refused tap answers with a reject haptic.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NowPlayingOptionsSheet(
    menu: List<NowPlayingAction>,
    editable: List<NowPlayingAction>,
    pins: Set<NowPlayingAction>,
    visualState: ActionVisualState,
    hiddenReason: (NowPlayingAction) -> String?,
    accent: Color,
    onAction: (NowPlayingAction) -> Unit,
    onTogglePin: (NowPlayingAction) -> Unit,
    onResetPins: () -> Unit,
    /** The button beside the title (Settings > Appearance > Button beside the title), edited here in place. */
    titleButton: TitleButton,
    onTitleButton: (TitleButton) -> Unit,
    onDismiss: () -> Unit,
    sheetState: androidx.compose.material3.SheetState,
    /**
     * "Find a better match", the menu's first row while the song streams on this phone's own queue
     * ([canFindBetterMatch]); null hides it. Not an action to pin: it is about this song's version, not the player.
     */
    onFindBetterMatch: (() -> Unit)? = null,
    /**
     * "Radio options", the Start a radio sheet, while Settings' "Start radio right away" makes the radio button skip
     * it; null hides it. Right after Start radio when that is in the menu, else last. Not an action to pin.
     */
    onRadioOptions: (() -> Unit)? = null,
    /** "Edit details" of the playing song, the menu's last row; null hides it. Not an action to pin. */
    onEditSong: (() -> Unit)? = null,
) {
    val extendedColors = com.stash.core.ui.theme.StashTheme.extendedColors
    var editing by rememberSaveable { mutableStateOf(false) }
    StashModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = extendedColors.elevatedSurface,
        // Its bars follow the sheet, not Material's grey content colour: no white strip in dark.
        properties = com.stash.core.ui.components.sheetBarsFollow(extendedColors.elevatedSurface),
    ) {
        AnimatedContent(
            targetState = editing,
            transitionSpec = { fadeIn(tween(200, delayMillis = 60)) togetherWith fadeOut(tween(120)) },
            label = "options-edit",
        ) { isEditing ->
            if (isEditing) {
                PinEditor(
                    editable = editable,
                    pins = pins,
                    hiddenReason = hiddenReason,
                    accent = accent,
                    onTogglePin = onTogglePin,
                    onResetPins = onResetPins,
                    titleButton = titleButton,
                    onTitleButton = onTitleButton,
                    onDone = { editing = false },
                )
            } else {
                // It scrolls: with Sessions' rows (Go live, Post to Community) the menu is taller than a phone's
                // sheet, and the last rows (Download, Flag as Wrong Match) were out of reach (owner's P6, 12-02).
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp)
                        .padding(bottom = 36.dp),
                ) {
                    val resources = LocalResources.current
                    SheetHeader(title = stringResource(R.string.np_options_title), action = stringResource(R.string.np_options_edit), onAction = { editing = true })
                    onFindBetterMatch?.let { onClick ->
                        BetterMatchOptionRow(accent = accent, onClick = onClick)
                        if (menu.isNotEmpty()) Spacer(modifier = Modifier.height(8.dp))
                    }
                    menu.forEachIndexed { i, action ->
                        if (i > 0) Spacer(modifier = Modifier.height(8.dp))
                        val v = actionVisual(action, visualState, resources)
                        SheetOptionRow(icon = v.icon, label = v.label, onClick = { onAction(action) })
                        if (action == NowPlayingAction.RADIO) onRadioOptions?.let { RadioOptionsRow(it) }
                    }
                    if (NowPlayingAction.RADIO !in menu) onRadioOptions?.let { RadioOptionsRow(it, first = menu.isEmpty()) }
                    onEditSong?.let { onClick ->
                        Spacer(modifier = Modifier.height(8.dp))
                        SheetOptionRow(icon = Icons.Default.Edit, label = stringResource(com.stash.core.ui.R.string.track_options_edit), onClick = onClick)
                    }
                }
            }
        }
    }
}

/** The menu's "Radio options" row: an ordinary [SheetOptionRow] with the radio's glyph. */
@Composable
private fun RadioOptionsRow(onClick: () -> Unit, first: Boolean = false) {
    if (!first) Spacer(modifier = Modifier.height(8.dp))
    SheetOptionRow(icon = RadioSignal.Icon, label = stringResource(R.string.np_radio_options), onClick = onClick)
}

/**
 * The menu's "Find a better match" row: [SheetOptionRow]'s proportions, its icon in the song's accent, and a
 * "Streaming" tag at the trailing edge (it changes only what streams now, never the library).
 */
@Composable
private fun BetterMatchOptionRow(accent: Color, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Default.FindReplace,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(24.dp),
        )
        Spacer(modifier = Modifier.width(16.dp))
        Text(
            text = stringResource(R.string.better_match_title),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = stringResource(R.string.better_match_tag),
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = accent,
            modifier = Modifier
                .background(accent.copy(alpha = 0.16f), androidx.compose.foundation.shape.RoundedCornerShape(50))
                .padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

/** Title centred, with a quiet text action at the trailing edge ("Edit", "Done"). */
@Composable
private fun SheetHeader(title: String, action: String, onAction: () -> Unit) {
    Box(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.align(Alignment.Center),
        )
        TextButton(onClick = onAction, modifier = Modifier.align(Alignment.CenterEnd)) {
            Text(action, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun PinEditor(
    editable: List<NowPlayingAction>,
    pins: Set<NowPlayingAction>,
    hiddenReason: (NowPlayingAction) -> String?,
    accent: Color,
    onTogglePin: (NowPlayingAction) -> Unit,
    onResetPins: () -> Unit,
    titleButton: TitleButton,
    onTitleButton: (TitleButton) -> Unit,
    onDone: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val view = LocalView.current
    val full = pinsFull(pins)
    // The pinned group reads in row order (Queue last, as it sits at the far right).
    val pinned = editable.filter { it in pins }.sortedBy { if (it == NowPlayingAction.QUEUE) 1 else 0 }
    val unpinned = editable.filter { it !in pins }
    val fullMessage = stringResource(R.string.np_pins_full)
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
        SheetHeader(title = stringResource(R.string.np_customize_top_bar), action = stringResource(R.string.np_done), onAction = onDone)
        // The cap, said before it bites; at the cap it turns accent and says what to do.
        val captionColor by animateColorAsState(
            if (full) accent else MaterialTheme.colorScheme.onSurfaceVariant,
            tween(250),
            label = "pin-caption",
        )
        Text(
            text = if (full) {
                fullMessage
            } else {
                stringResource(R.string.np_pins_cap_hint, NowPlayingAction.MAX_PINS)
            },
            style = MaterialTheme.typography.bodySmall,
            color = captionColor,
            textAlign = TextAlign.Center,
            // Polite live region: TalkBack reads the change when the row fills up.
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
        LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp)) {
            item(key = "h-pinned") { GroupLabel(stringResource(R.string.np_pins_in_top_bar, pins.size, NowPlayingAction.MAX_PINS), Modifier.animateItem()) }
            if (pinned.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = stringResource(R.string.np_pins_nothing_pinned),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.animateItem().padding(horizontal = 20.dp, vertical = 14.dp),
                    )
                }
            }
            items(pinned, key = { it.name }) { action ->
                PinRow(action, pinned = true, dimmed = false, hiddenReason(action), accent, Modifier.animateItem()) {
                    onTogglePin(action)
                }
            }
            item(key = "h-menu") { GroupLabel(stringResource(R.string.np_pins_in_this_menu), Modifier.animateItem().padding(top = 12.dp)) }
            items(unpinned, key = { it.name }) { action ->
                PinRow(action, pinned = false, dimmed = full, hiddenReason(action), accent, Modifier.animateItem()) {
                    if (full) {
                        // Refused at the cap: felt, and said aloud for TalkBack (storage
                        // enforces the cap too, inside the toggle's DataStore edit).
                        haptics.performHapticFeedback(HapticFeedbackType.Reject)
                        @Suppress("DEPRECATION")
                        view.announceForAccessibility(fullMessage)
                    } else {
                        onTogglePin(action)
                    }
                }
            }
            // The button beside the title, chosen in the same place as the pins (one of the list, or none).
            item(key = "h-title") { GroupLabel(stringResource(R.string.np_pins_beside_title), Modifier.animateItem().padding(top = 12.dp)) }
            items(TitleButton.entries, key = { "title-" + it.name }) { choice ->
                TitleChoiceRow(
                    choice = choice,
                    selected = choice == titleButton,
                    note = choice.action?.let(hiddenReason),
                    accent = accent,
                    modifier = Modifier.animateItem(),
                ) { onTitleButton(choice) }
            }
            if (pins != NowPlayingAction.DefaultPins) {
                item(key = "reset") {
                    Box(Modifier.fillMaxWidth().animateItem().padding(top = 8.dp), contentAlignment = Alignment.Center) {
                        TextButton(onClick = onResetPins) { Text(stringResource(R.string.np_pins_reset)) }
                    }
                }
            }
            // Clear of the 3-button / gesture bar, so the last row can scroll fully into view.
            item(key = "foot") { Spacer(Modifier.navigationBarsPadding().height(28.dp)) }
        }
    }
}

@Composable
private fun GroupLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = 20.dp, top = 4.dp, bottom = 4.dp),
    )
}

/**
 * An editor row in [SheetOptionRow]'s proportions, with a pin toggle at the
 * trailing edge (filled + accent when pinned). The whole row toggles, and reads
 * to TalkBack as a switch: "Share song, Pinned to the top bar".
 */
@Composable
private fun PinRow(
    action: NowPlayingAction,
    pinned: Boolean,
    dimmed: Boolean,
    note: String?,
    accent: Color,
    modifier: Modifier = Modifier,
    onToggle: () -> Unit,
) {
    val resources = LocalResources.current
    val label = when (action) {
        NowPlayingAction.CAST -> stringResource(R.string.play_on_title)
        NowPlayingAction.VIEW_ARTIST -> stringResource(R.string.np_action_view_artist)
        NowPlayingAction.LISTEN_TOGETHER -> stringResource(R.string.session_start)
        else -> editorLabel(action, resources)
    }
    val onSurface = MaterialTheme.colorScheme.onSurface
    val pinTint by animateColorAsState(
        when {
            pinned -> accent
            dimmed -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        },
        tween(200),
        label = "pin",
    )
    val stateText = stringResource(
        when {
            pinned -> R.string.np_pins_state_pinned
            dimmed -> R.string.np_pins_state_full
            else -> R.string.np_pins_state_menu
        },
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .toggleable(value = pinned, role = Role.Switch, onValueChange = { onToggle() })
            .semantics {
                contentDescription = label
                stateDescription = stateText
            }
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = actionVisual(action, ActionVisualState(), resources).icon,
            contentDescription = null,
            tint = onSurface,
            modifier = Modifier.size(24.dp),
        )
        Spacer(modifier = Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
            Text(text = label, style = MaterialTheme.typography.bodyLarge, color = onSurface)
            if (note != null) {
                Text(
                    text = note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Icon(
            imageVector = if (pinned) Icons.Filled.PushPin else Icons.Outlined.PushPin,
            contentDescription = null,
            tint = pinTint,
            modifier = Modifier.size(22.dp),
        )
    }
}

/** What the editor calls a title-side button (the Settings names, in the editor's words). */
internal fun titleChoiceLabel(choice: TitleButton, resources: Resources): String = when (choice) {
    TitleButton.SLEEP_TIMER -> resources.getString(R.string.np_title_choice_sleep_timer)
    TitleButton.NONE -> resources.getString(R.string.np_title_choice_none)
    else -> editorLabel(requireNotNull(choice.action), resources)
}

/**
 * An editor row for one title-side button, in [PinRow]'s proportions: the button's icon, its name, and a check
 * at the trailing edge (accent) for the one chosen. The whole row selects, and reads to TalkBack as a radio.
 */
@Composable
private fun TitleChoiceRow(
    choice: TitleButton,
    selected: Boolean,
    note: String?,
    accent: Color,
    modifier: Modifier = Modifier,
    onSelect: () -> Unit,
) {
    val resources = LocalResources.current
    val label = titleChoiceLabel(choice, resources)
    val onSurface = MaterialTheme.colorScheme.onSurface
    val icon = when (choice) {
        TitleButton.SLEEP_TIMER -> Icons.Filled.Bedtime
        TitleButton.NONE -> Icons.Filled.Block
        else -> actionVisual(requireNotNull(choice.action), ActionVisualState(), resources).icon
    }
    val stateText = stringResource(if (selected) R.string.np_title_choice_beside else R.string.np_title_choice_not_beside)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .semantics {
                contentDescription = label
                stateDescription = stateText
            }
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = onSurface, modifier = Modifier.size(24.dp))
        Spacer(modifier = Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
            Text(text = label, style = MaterialTheme.typography.bodyLarge, color = onSurface)
            if (note != null) {
                Text(text = note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (selected) {
            Icon(imageVector = Icons.Filled.Check, contentDescription = null, tint = accent, modifier = Modifier.size(22.dp))
        }
    }
}
