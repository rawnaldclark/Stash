package com.stash.core.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.CircleShape
import com.stash.core.ui.components.motion.pressScale

/**
 * The like button: a plus in a circle; liked, the circle fills with the accent and the plus turns
 * into a check (the desktop app's button, see [LikeGlyph]). Tap on an unliked track adds it to the
 * local Stash Liked Songs playlist; tap on a liked track removes it. Stash-only by design: no fan-out
 * to external services on tap. The Spotify auto-save scrobbler runs separately and is one-way.
 *
 * The visible glyph is [size] (default 24.dp) but the clickable surface is at least the Material3
 * minimum interactive size (48.dp). Pressing scales it down a hair, as the desktop's does.
 *
 * @param isLiked      True if the track is in the Stash Liked Songs playlist.
 * @param onTap        Toggles the Stash-liked state.
 * @param unlikedTint  Outline and plus colour when NOT liked; null = `onSurface`.
 * @param likedTint    Disc colour when liked; null = the theme's `primary`. Now Playing passes the
 *                     album's accent so the disc follows the record.
 * @param likedInk     The check's colour on the disc; null = `onPrimary` (pass the accent's `onAccent`
 *                     with a custom [likedTint]).
 * @param size         Visible glyph size. The hit area is always at least 48.dp.
 * @param label       What a screen reader says; null = "Like" / "Unlike".
 * @param identity     What the button is showing (e.g. the track id). A new value redraws at rest
 *                     with no animation, so a recycled row or a new song never plays the toggle.
 */
@Composable
fun LikeButton(
    isLiked: Boolean,
    onTap: () -> Unit,
    modifier: Modifier = Modifier,
    unlikedTint: Color? = null,
    size: Dp = 24.dp,
    likedTint: Color? = null,
    likedInk: Color? = null,
    identity: Any? = null,
    label: String? = null,
) {
    val spoken = label ?: if (isLiked) "Unlike" else "Like"
    val source = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clickable(
                interactionSource = source,
                indication = null,
                onClick = onTap,
                role = Role.Button,
            )
            // Round the button and not the glyph, in the glyph's own light or dark: the accent is what a liked one is filled with.
            .tvFocusRingOf(source, CircleShape, (unlikedTint ?: MaterialTheme.colorScheme.onSurface).copy(alpha = 1f))
            .semantics { contentDescription = spoken },
        contentAlignment = Alignment.Center,
    ) {
        LikeGlyph(
            liked = isLiked,
            tint = unlikedTint ?: MaterialTheme.colorScheme.onSurface,
            likedTint = likedTint ?: MaterialTheme.colorScheme.primary,
            likedInk = likedInk ?: MaterialTheme.colorScheme.onPrimary,
            size = size,
            identity = identity,
            modifier = Modifier.pressScale(source, ring = false),
        )
    }
}
