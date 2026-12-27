package com.stash.feature.community.sessions

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.stash.core.model.community.CrowdFace
import com.stash.core.ui.ambient.rememberReducedMotion
import com.stash.core.ui.components.personColor
import com.stash.feature.community.R

/*
 * The small parts Sessions' rows and pages share: the live red and its dot, a room's faces, a station's score.
 */

/** The red of everything on the air. */
internal val LiveRed = Color(0xFFF05252)

/** Dark ink on a person's colour, as a room's faces. */
internal val FaceInk = Color(0xFF10101A)

/** The on-air dot. It breathes (2 s) unless animations are off; drawn in the layer, so nothing recomposes for it. */
@Composable
internal fun LiveDot(size: Dp, modifier: Modifier = Modifier, pulsing: Boolean = true, color: Color = LiveRed) {
    val dot = modifier.size(size).background(color, CircleShape)
    if (!pulsing || rememberReducedMotion()) {
        Box(dot)
        return
    }
    val breath by rememberInfiniteTransition(label = "live").animateFloat(
        initialValue = 1f,
        targetValue = 0.3f,
        animationSpec = infiniteRepeatable(tween(1_000, easing = LinearEasing), RepeatMode.Reverse),
        label = "liveDot",
    )
    Box(Modifier.graphicsLayer { alpha = breath }.then(dot))
}

/**
 * The first faces of a room, the host first, each in their room colour with their initial, overlapping. TalkBack
 * skips them: the line beside them says how many are there.
 */
@Composable
internal fun Faces(crowd: List<CrowdFace>, size: Dp, modifier: Modifier = Modifier) {
    val gap = MaterialTheme.colorScheme.background
    Row(modifier.clearAndSetSemantics { }, horizontalArrangement = Arrangement.spacedBy(-(size * 0.21f))) {
        for (face in crowd.take(MAX_FACES)) {
            Box(
                Modifier.size(size).border(2.dp, gap, CircleShape).padding(1.dp).clip(CircleShape).background(personColor(face.id)),
                contentAlignment = Alignment.Center,
            ) {
                // Its own line height: the theme's (24 sp) is taller than a small face, and pushed the letter down and out.
                val letter = (size.value * 0.42f).sp
                Text(face.i?.take(1)?.uppercase() ?: "?", color = FaceInk, fontWeight = FontWeight.Bold, fontSize = letter, lineHeight = letter * 1.2f, maxLines = 1)
            }
        }
    }
}

/** How many faces a card shows (the Worker sends up to 4). */
private const val MAX_FACES = 4

/** A station's score, "▲ 48": TalkBack hears "48 votes". */
@Composable
internal fun Score(score: Int, modifier: Modifier = Modifier) {
    val spoken = pluralStringResource(com.stash.core.ui.R.plurals.votes, score, score)
    Text(
        stringResource(R.string.sessions_score, score),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        modifier = modifier.semantics { contentDescription = spoken },
    )
}
