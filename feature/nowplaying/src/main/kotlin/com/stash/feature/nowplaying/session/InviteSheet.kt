package com.stash.feature.nowplaying.session

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.ui.ambient.LocalAlbumChrome
import com.stash.core.ui.components.StashModalBottomSheet
import com.stash.core.ui.components.sheetBarsFollow
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.nowplaying.R
import com.stash.feature.nowplaying.listen.copyInvite
import com.stash.feature.nowplaying.listen.formatCode
import com.stash.feature.nowplaying.listen.shareInvite

/** A code as it is read out: "R 2 Y H W S 5 5", which a screen reader says letter by letter. */
internal fun spokenCode(code: String): String = code.toList().joinToString(" ")

/**
 * A private session's invite in the open room: its code, and the way to the QR code and the link. At the top while
 * nobody else is here, under the crowd after that.
 */
@Composable
internal fun InviteCard(code: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val ext = StashTheme.extendedColors
    val scheme = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.large
    val said = stringResource(R.string.invite_card_spoken, spokenCode(code))
    Row(
        modifier
            .fillMaxWidth()
            .tvFocusRing(shape)
            .clip(shape)
            .background(ext.glassBackground)
            .border(1.dp, ext.glassBorder, shape)
            .clickable(role = Role.Button, onClick = onClick)
            // Said once: its own texts would be read after this, the code as one word.
            .clearAndSetSemantics { contentDescription = said }
            .heightIn(min = 60.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.invite_friends), style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), color = scheme.onSurface)
            Text(
                formatCode(code),
                style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace, letterSpacing = 1.sp),
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(Icons.Rounded.QrCode2, contentDescription = null, tint = scheme.onSurface, modifier = Modifier.size(28.dp))
    }
}

/**
 * Inviting someone, the same for both kinds of session: a QR code any phone's camera opens, the code to type, and the
 * link to copy or send. A private session's link opens this very room; a public one's is its station's page.
 * [station]: the station's name, for a public one.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InviteSheet(room: ListenTogetherState.InRoom, station: String?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val ground = StashTheme.extendedColors.elevatedSurface
    val scheme = MaterialTheme.colorScheme
    val name = station ?: stringResource(R.string.room_station)
    val share = {
        if (room.isPrivate) {
            shareInvite(context, room.url)
        } else {
            val text = context.getString(R.string.room_share_text, name, room.url)
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
            runCatching { context.startActivity(Intent.createChooser(send, null)) }
        }
        Unit
    }
    StashModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ground,
        properties = sheetBarsFollow(ground),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                stringResource(R.string.invite_title),
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                if (room.isPrivate) stringResource(R.string.invite_body_private) else stringResource(R.string.invite_body_public, name),
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp, start = 12.dp, end = 12.dp),
            )
            Spacer(Modifier.height(20.dp))
            QrCard(room.url, description = stringResource(R.string.invite_qr_spoken), modifier = Modifier.width(216.dp))
            Spacer(Modifier.height(16.dp))
            val said = spokenCode(room.code)
            Text(
                formatCode(room.code),
                style = MaterialTheme.typography.headlineSmall.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, letterSpacing = 2.sp),
                color = scheme.onSurface,
                maxLines = 1,
                modifier = Modifier.semantics { contentDescription = said },
            )
            Text(
                stringResource(R.string.invite_code_hint),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 2.dp),
            )
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                InviteButton(Icons.Rounded.ContentCopy, stringResource(R.string.invite_copy), strong = false) { copyInvite(context, room.url) }
                InviteButton(Icons.Rounded.Share, stringResource(R.string.invite_share), strong = true, onClick = share)
            }
        }
    }
}

@Composable
private fun RowScope.InviteButton(icon: ImageVector, text: String, strong: Boolean, onClick: () -> Unit) {
    val chrome = LocalAlbumChrome.current
    val ink = if (strong) chrome.onAccent else MaterialTheme.colorScheme.onSurface
    val ground = if (strong) Modifier.background(chrome.accent) else Modifier.border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f), CircleShape)
    Box(
        Modifier.weight(1f).heightIn(min = 52.dp).tvFocusRing(CircleShape).clip(CircleShape).then(ground).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, contentDescription = null, tint = ink, modifier = Modifier.size(18.dp))
            Text(text, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
