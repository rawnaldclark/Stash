package com.stash.core.ui.components.streaming

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stash.core.common.constants.StashConstants
import com.stash.core.ui.R
import com.stash.core.ui.ambient.LocalAlbumChrome
import com.stash.core.ui.ambient.rememberLiveReducedMotion
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.theme.StashMotion
import com.stash.core.ui.theme.StashTheme

/**
 * The Online / Offline control, as a top-bar affordance (owner's pick "A", 2026-12-12).
 *
 * Online, the mode you are in almost all the time, is a quiet hand-drawn globe among the bar's other
 * icons: no box, no word. Offline is the mode that hides songs, so it speaks: the globe fills into a
 * white disc with a down arrow and "Offline" slides out beside it, on a faint wash of the album
 * colour. The change between the two is a short morph ([ModeGlyph]); the word and the wash slide out
 * from the mark and back. Taps go to [onClick], which opens the picker sheet; nothing about what a
 * tap does lives here.
 *
 * Visibility is gated on [StashConstants.STREAMING_ENGINE_ENABLED]; with the flag off it draws nothing.
 *
 * @param streamingEnabled `true` = Online, `false` = Offline (the preference's own sense)
 * @param overCover `true` on the album and artist heroes, where the control floats over artwork: it is
 *   then Back's size (48 dp), Online sits in Back's glass circle and Offline on dark glass, so the mark
 *   reads on any cover.
 */
@Composable
fun StreamingModeChip(
    streamingEnabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    overCover: Boolean = false,
) {
    if (!StashConstants.STREAMING_ENGINE_ENABLED) return

    val offline = !streamingEnabled
    val colors = MaterialTheme.colorScheme
    val extended = StashTheme.extendedColors
    val still = rememberLiveReducedMotion()
    val med = StashMotion.DUR_MED_MS
    val standard = StashMotion.EaseStandard

    // What the control wears in each place (dp values from the design page's "Sizes and colours").
    val onlineTint = if (overCover) colors.onSurface else colors.onSurfaceVariant
        val disc = if (overCover) Color(0xFFF4F4F8) else colors.onSurface
    val arrowInk = if (overCover) Color(0xFF06060C) else colors.background
    val text = if (overCover) Color(0xFFF4F4F8) else colors.onSurface
    val restHeight = if (overCover) 48.dp else 40.dp
    val offlineHeight = if (overCover) 48.dp else 36.dp

    val height by animateDpAsState(
        if (offline) offlineHeight else restHeight,
        if (still) snap() else tween(med, easing = standard),
        label = "modeHeight",
    )
    // The pill's fill: Offline's wash on a bar, dark glass over a cover. Online over a cover is Back's glass circle.
    val chrome = LocalAlbumChrome.current
    val clear = if (overCover) extended.glassBackground else chrome.wash.copy(alpha = 0f)
    val filled = if (overCover) Color.Black.copy(alpha = 0.5f) else chrome.wash
    val fillColor by animateColorAsState(
        if (offline) filled else clear,
        if (still) snap() else tween(med, easing = standard),
        label = "modeFill",
    )
    val hairline = if (overCover && offline) Color(0xFFE8E8F0).copy(alpha = 0.18f) else Color.Transparent

    val change = stringResource(R.string.mode_cd_change)
    val description = stringResource(if (offline) R.string.mode_cd_offline else R.string.mode_cd_online)

    Row(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .semantics(mergeDescendants = true) { contentDescription = description }
            .tvFocusRing(CircleShape)
            .clip(CircleShape)
            .background(fillColor, CircleShape)
            .border(1.dp, hairline, CircleShape)
            .clickable(onClickLabel = change, role = Role.Button, onClick = onClick)
            // The mark is 24 dp: this padding makes Online a 40 dp circle (48 over a cover) and sets
            // Offline's start edge; the word brings its own gap and end padding.
            .padding(horizontal = (restHeight - 24.dp) / 2, vertical = (height - 24.dp) / 2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ModeGlyph(
            offline = offline,
            tint = onlineTint,
            disc = disc,
            ink = arrowInk,
            size = 24.dp,
        )
        AnimatedVisibility(
            visible = offline,
            enter = if (still) EnterTransition.None else fadeIn(tween(med, easing = standard)) +
                expandHorizontally(tween(med, easing = standard), expandFrom = Alignment.Start),
            exit = if (still) ExitTransition.None else fadeOut(tween(StashMotion.DUR_SHORT_MS, easing = standard)) +
                shrinkHorizontally(tween(med, easing = standard), shrinkTowards = Alignment.Start),
        ) {
            Text(
                text = stringResource(R.string.mode_offline),
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = text,
                maxLines = 1,
                modifier = Modifier.padding(start = 8.dp, end = 6.dp),
            )
        }
    }
}
