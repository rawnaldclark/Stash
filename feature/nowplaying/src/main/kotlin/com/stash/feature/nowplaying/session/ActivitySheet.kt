package com.stash.feature.nowplaying.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import com.stash.core.ui.components.StashModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.stash.core.ui.components.buttons.TextButton
import com.stash.core.ui.components.personColor
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.nowplaying.R
import com.stash.feature.nowplaying.listen.PersonAvatar
import kotlinx.coroutines.delay

/** Under the host's feed: "See all 20", once the room has done something. */
@Composable
internal fun SeeAllActivity(log: ActivityLog, ink: Color, onClick: () -> Unit, modifier: Modifier = Modifier) {
    if (log.items.isEmpty()) return
    TextButton(onClick = onClick, modifier = modifier.heightIn(min = 40.dp)) {
        Text(
            stringResource(R.string.activity_see_all, log.items.size),
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = ink,
        )
    }
}

/**
 * Everything the room did this session, newest first (the booth mockup C's See all, owner 12-02): who, what they did,
 * the face or the phrase or the song, and how long ago.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ActivitySheet(log: ActivityLog, private: Boolean, onDismiss: () -> Unit) {
    val ground = StashTheme.extendedColors.elevatedSurface
    // "3 min" moves on while the sheet is open.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000)
            now = System.currentTimeMillis()
        }
    }
    StashModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ground,
        properties = com.stash.core.ui.components.sheetBarsFollow(ground),
    ) {
        Text(
            stringResource(R.string.activity_title, log.items.size),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(horizontal = 20.dp).semantics { heading() },
        )
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding().padding(top = 8.dp, bottom = 12.dp)) {
            items(log.items, key = { it.id }) { a -> ActivityRow(a, private, now) }
        }
    }
}

@Composable
private fun ActivityRow(a: RoomActivity, private: Boolean, now: Long) {
    val scheme = MaterialTheme.colorScheme
    val someone = stringResource(R.string.listen_someone)
    val verb = stringResource(
        when (a.kind) {
            RoomActivity.Kind.FACE -> R.string.activity_reacted
            RoomActivity.Kind.PHRASE -> R.string.activity_said
            RoomActivity.Kind.JOIN -> if (private) R.string.private_activity_joined else R.string.activity_joined
            RoomActivity.Kind.REQUEST -> R.string.activity_asked
        },
    )
    val what = when (a.kind) {
        RoomActivity.Kind.FACE -> faceText(a.what)
        RoomActivity.Kind.PHRASE -> phraseRes(a.what)?.let { "“${stringResource(it)}”" }
        RoomActivity.Kind.JOIN -> null
        RoomActivity.Kind.REQUEST -> a.what
    }
    val min = minutesAgo(a.at, now)
    val ago = when {
        min < 1 -> stringResource(R.string.activity_now)
        min < 60 -> stringResource(R.string.activity_minutes, min.toInt())
        else -> stringResource(R.string.activity_hours, (min / 60).toInt(), (min % 60).toString().padStart(2, '0'))
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 20.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PersonAvatar(a.who, a.name, 28.dp)
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = personColor(a.who), fontWeight = FontWeight.SemiBold)) { append(a.name ?: someone) }
                withStyle(SpanStyle(color = scheme.onSurfaceVariant)) { append(" $verb") }
                if (what != null) append(" $what")
            },
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Text(ago, style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
    }
}
