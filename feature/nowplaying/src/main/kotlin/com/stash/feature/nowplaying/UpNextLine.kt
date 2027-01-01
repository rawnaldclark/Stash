package com.stash.feature.nowplaying

import androidx.compose.foundation.clickable
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.stash.core.ui.components.tvFocusRing
import com.stash.feature.nowplaying.ui.LocalNpSpacing
import com.stash.feature.nowplaying.ui.npInk

/**
 * "Up next · Title — Artist" under Now Playing's transport, one line, quiet ink. A tap opens the
 * queue sheet. Empty, but still holding its height, when nothing is coming ([peek] null); see
 * [upNextPeek] for what counts as next under shuffle, repeat and radio. Not in a session, whose Up
 * next is in its room.
 *
 * Centred whatever the title's alignment, as the View lyrics bar is: it belongs to the controls
 * above it, not to the title block.
 *
 * One TalkBack node: "Up next: Title by Artist. Opens the queue.", a button.
 */
@Composable
internal fun UpNextLine(
    peek: UpNextPeek?,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // The line's height (NpSpacing.upNextHeight, 40 dp), taken whether or not it shows: the queue
    // running out on its last song must not grow the art under the listener's eyes. 40 dp: a
    // comfortable target for a full-width row without costing the art a full 48.
    val spacing = LocalNpSpacing.current
    val height = spacing.upNextHeight.dp
    if (peek == null) {
        Box(modifier = modifier.fillMaxWidth().height(height))
        return
    }
    val resources = LocalResources.current
    val description = upNextDescription(peek, resources)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(12.dp))
            .tvFocusRing(RoundedCornerShape(12.dp), npInk())
            .clickable(role = Role.Button, onClick = onOpen)
            .semantics { contentDescription = description }
            .padding(horizontal = spacing.upNextSidePadding.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = buildAnnotatedString {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(stringResource(R.string.np_up_next_prefix)) }
                append(" · ")
                append(upNextDetail(peek, resources))
            },
            style = MaterialTheme.typography.labelMedium,
            color = npInk().copy(alpha = 0.6f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            // The row's description says it all, and where a tap goes.
            modifier = Modifier.clearAndSetSemantics { },
        )
    }
}
