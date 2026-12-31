package com.stash.feature.community

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.stash.core.ui.ambient.LocalAlbumChrome
import com.stash.core.ui.components.MinTouch
import com.stash.core.ui.components.ShimmerPlaceholder
import com.stash.core.ui.components.tvFocusRingOf
import com.stash.core.ui.theme.StashTheme

/*
 * What the Community lists show instead of posts, in the app's own family: glass cards with an icon, a line and one
 * action, and skeletons while a list loads.
 */

/** What an empty or failed list shows: a glass card with an icon, a line, a quieter line and one action. */
@Composable
internal fun StateCard(
    icon: ImageVector,
    title: String,
    body: String,
    action: String?,
    onAction: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** A quieter second action under the first (Home's error card: post anyway). */
    secondary: Pair<String, () -> Unit>? = null,
) {
    val chrome = LocalAlbumChrome.current
    val ext = StashTheme.extendedColors
    val shape = MaterialTheme.shapes.large
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(ext.glassBackground)
            .border(1.dp, ext.glassBorder, shape)
            .padding(horizontal = 20.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(48.dp).clip(CircleShape).background(chrome.wash), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = chrome.ink, modifier = Modifier.size(24.dp))
        }
        Spacer(Modifier.height(12.dp))
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(4.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        if (action != null && onAction != null) {
            Spacer(Modifier.height(12.dp))
            // A 40 dp button in a 48 dp tap area, as Material's own buttons.
            val interaction = remember { MutableInteractionSource() }
            Box(
                Modifier
                    .heightIn(min = MinTouch)
                    .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onAction),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .heightIn(min = 40.dp)
                        .tvFocusRingOf(interaction, CircleShape)
                        .clip(CircleShape)
                        .background(chrome.accent)
                        .indication(interaction, ripple())
                        .padding(horizontal = 22.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(action, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = chrome.onAccent)
                }
            }
        }
        if (secondary != null) {
            Box(
                Modifier
                    .heightIn(min = MinTouch)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = secondary.second)
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(secondary.first, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = chrome.ink)
            }
        }
    }
}

/** Nothing loaded and the last try failed. */
@Composable
internal fun ErrorCard(onRetry: () -> Unit, modifier: Modifier = Modifier, onPost: (() -> Unit)? = null) = StateCard(
    icon = Icons.Rounded.CloudOff,
    title = stringResource(R.string.community_error_title),
    body = stringResource(R.string.community_error_body),
    action = stringResource(R.string.community_retry),
    onAction = onRetry,
    modifier = modifier,
    secondary = onPost?.let { stringResource(R.string.community_mine_empty_action) to it },
)

/** Loaded and empty: on Your posts, "You have no posts up"; elsewhere "Nothing posted this week yet · Be the first". */
@Composable
internal fun EmptyCard(segment: Segment?, onPost: () -> Unit, modifier: Modifier = Modifier) {
    if (segment == Segment.MINE) {
        StateCard(
            icon = Icons.Rounded.LibraryMusic,
            title = stringResource(R.string.community_mine_empty_title),
            body = stringResource(R.string.community_mine_empty_body),
            action = stringResource(R.string.community_mine_empty_action),
            onAction = onPost,
            modifier = modifier,
        )
    } else {
        StateCard(
            icon = Icons.Rounded.Forum,
            title = stringResource(if (segment == Segment.NEW) R.string.community_new_empty_title else R.string.community_empty_title),
            body = stringResource(R.string.community_empty_body),
            action = stringResource(R.string.community_empty_action),
            onAction = onPost,
            modifier = modifier,
        )
    }
}

/** A list row while its list loads: the cover, the sentence and the line under it, and the votes, where the row's own will be. */
@Composable
internal fun RowSkeleton() {
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ShimmerPlaceholder(Modifier.size(RowCoverSize), shape = MaterialTheme.shapes.small)
        Column(Modifier.weight(1f)) {
            ShimmerPlaceholder(Modifier.width(170.dp).height(14.dp), shape = MaterialTheme.shapes.extraSmall)
            Spacer(Modifier.height(8.dp))
            ShimmerPlaceholder(Modifier.width(120.dp).height(10.dp), shape = MaterialTheme.shapes.extraSmall)
        }
        ShimmerPlaceholder(Modifier.width(48.dp).height(12.dp), shape = MaterialTheme.shapes.extraSmall)
    }
}
