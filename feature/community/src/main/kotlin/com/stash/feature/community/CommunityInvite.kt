package com.stash.feature.community

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.ui.ambient.rememberCoverRoles
import com.stash.core.ui.components.buttons.Button
import com.stash.core.ui.components.buttons.TextButton

/**
 * The song Home's card about Community opens with, or null for no card. It's looked at when Home comes back to the front,
 * never while someone is on it: nothing pushes into Home under a finger, and the song stays the same while the card is up.
 * Answered, it goes at once.
 */
@Composable
fun rememberCommunityInvite(host: CommunityHostViewModel): CommunityHostViewModel.Played? {
    val invite by host.invite.collectAsStateWithLifecycle()
    var shown by remember { mutableStateOf<CommunityHostViewModel.Played?>(null) }
    LifecycleResumeEffect(host) {
        shown = host.invite.value
        onPauseOrDispose {}
    }
    return shown.takeIf { invite != null }
}

/** Longer titles than this are cut in the card's sentence, so its question always fits. */
private const val TITLE_MAX = 42

/**
 * Before Community is on: Front row with your own last song in it, once. "You just played Hide To Seek. What's everyone
 * else playing?", what Community is, that it's off, and Turn on or Not now. Nothing about it is sent anywhere.
 */
@Composable
fun CommunityInvite(played: CommunityHostViewModel.Played, onTurnOn: () -> Unit, onNotNow: () -> Unit) {
    val roles = rememberCoverRoles(played.art)
    val title = if (played.title.length > TITLE_MAX) played.title.take(TITLE_MAX - 1).trimEnd() + "\u2026" else played.title
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        val stage = rememberStageText()
        val height = stageHeight(maxWidth, StageTop.HEADER)
        CoverStage(played.art, { stage.y }, StageTop.HEADER, roles.accent, Modifier.fillMaxWidth().height(height), own = true)
        Column(stage.block(Modifier.fillMaxWidth().heightIn(min = height)), verticalArrangement = Arrangement.Bottom) {
            Column(stage.text(Modifier.fillMaxWidth().padding(horizontal = 20.dp))) {
                LitSentence(
                    pieces = sentence(words().getString(R.string.community_invite_title), title),
                    modifier = Modifier.semantics { heading() },
                    style = SentenceStyle.copy(fontSize = 27.sp, lineHeight = 32.sp),
                    maxLines = 5,
                )
                Text(
                    stringResource(R.string.community_invite_body),
                    style = MaterialTheme.typography.bodyMedium.onCover(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onTurnOn,
                        colors = ButtonDefaults.buttonColors(containerColor = roles.accent, contentColor = roles.onAccent),
                        shape = CircleShape,
                        modifier = Modifier.height(48.dp),
                    ) { Text(stringResource(R.string.community_invite_on), style = MaterialTheme.typography.titleSmall) }
                    TextButton(onClick = onNotNow, modifier = Modifier.height(48.dp)) {
                        Text(stringResource(R.string.community_invite_not_now), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onBackground)
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
        }
    }
}
