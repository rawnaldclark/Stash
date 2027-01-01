package com.stash.feature.settings.components

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.stash.core.ui.components.buttons.TextButton
import com.stash.data.download.lossless.ProbeState
import com.stash.data.download.lossless.RoutingRow
import com.stash.data.download.lossless.RoutingState
import com.stash.feature.settings.R

/**
 * ROUTING status block for the lossless source chain.
 *
 * Renders [rows] verbatim and in their order — they are built in
 * [com.stash.data.download.lossless.LosslessAvailability] from the same predicates
 * the source and downloads read, so this block cannot claim a path the resolver
 * does not have. They come in the order a song asks them, which is what the `↳`
 * rows say; never sort them here. It used to hardcode a single "Qobuz — active"
 * row, which was only ever true while a token pool shipped.
 *
 * Two rules this block has to follow, both learned the hard way:
 *  - **Say what is true right now.** It previously advertised a second source that
 *    "fills in when a track isn't on Qobuz", and that line stayed on screen long
 *    after the source was gone. A panel that explains where the user's audio comes
 *    from is worse than useless when it is wrong. Hence: no hardcoded rows here, ever.
 *  - **Name what the user recognises, not our plumbing.** "Qobuz" is a service they
 *    can look up; a proxy hostname means nothing to them and exposes our supply
 *    chain. When a source is retired, its row goes — do not leave it greyed out as
 *    decoration.
 *
 * Visual: mono caps header, indented `↳` rows, small status dots.
 *
 * Honesty caveat: rows describe CONFIGURATION, not liveness. There is still no
 * health telemetry — that arrives with the relay's `/v1/status` in Plan B — and a
 * connected account inside its dead-cooldown must not flicker to "offline", so a
 * row never claims a path is reachable, only that it is set up. The one exception is
 * the on-demand snapshot: [probe] holds the last "Check again" result per row id, and
 * the dot and pill follow it once one exists. A row that is not set up is never probed
 * and keeps its configuration text.
 */
@Composable
internal fun LosslessRoutingStatus(
    rows: List<RoutingRow>,
    probe: Map<String, ProbeState>,
    checking: Boolean,
    onCheck: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * Opens the play order (Settings › Add-ons), where these rows are dragged. Null: no Change
     * order button. Shown only when [canChangeOrder]: one path set up has nothing to be put ahead of.
     */
    onChangeOrder: (() -> Unit)? = null,
) {
    if (rows.isEmpty()) return // pre-first-emission; the header alone would read as "no sources"
    val mono = FontFamily.Monospace
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.settings_lossless_routing_header),
            fontFamily = mono,
            style = MaterialTheme.typography.labelSmall.copy(
                letterSpacing = 1.2.sp,
                fontWeight = FontWeight.Bold,
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(4.dp))
        rows.forEach { row ->
            RoutingRowLine(
                host = row.label,
                configured = row.state != RoutingState.NOT_CONFIGURED,
                statusLabel = row.detail,
                probe = probe[row.id],
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            // Never enumerate sources here: the rows above are the authority, and a
            // copy that names paths ends up crediting a user with ones they don't have.
            text = stringResource(R.string.settings_lossless_routing_footer),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onCheck, enabled = !checking) {
                Text(
                    stringResource(
                        if (checking) R.string.settings_sources_checking else R.string.settings_sources_check_again,
                    ),
                )
            }
            // The order these rows are asked in is the play order. It is dragged on Settings › Add-ons,
            // and without this a listener reading the order here had no way to it (#1112).
            if (onChangeOrder != null && canChangeOrder(rows)) {
                TextButton(onClick = onChangeOrder) {
                    Text(stringResource(R.string.settings_lossless_routing_change_order))
                }
            }
        }
    }
}

/**
 * Whether the routing block offers Change order: two or more of its paths are set up, so one can be
 * put ahead of another. A path that isn't set up (no Qobuz account, Tidal switched off) has no row
 * to drag on Settings › Add-ons, so it doesn't count.
 */
internal fun canChangeOrder(rows: List<RoutingRow>): Boolean =
    rows.count { it.state != RoutingState.NOT_CONFIGURED } >= 2

@StringRes
private fun ProbeState.labelRes(): Int = when (this) {
    ProbeState.Ready -> R.string.source_state_ready
    ProbeState.NotAnswering -> R.string.source_state_not_answering
    ProbeState.Checking -> R.string.settings_sources_checking
    ProbeState.Paused -> R.string.source_state_paused
    ProbeState.LimitReached -> R.string.source_state_limit_reached
    ProbeState.Off -> R.string.source_state_off
}

/**
 * Single row inside [LosslessRoutingStatus]: indent arrow, host name,
 * status dot + label. [probe] null = no check has run: the dot and label show configuration.
 */
@Composable
private fun RoutingRowLine(
    host: String,
    configured: Boolean,
    statusLabel: String,
    probe: ProbeState?,
) {
    val mono = FontFamily.Monospace
    val scheme = MaterialTheme.colorScheme

    val dotColor = when (probe) {
        ProbeState.Ready -> scheme.primary
        ProbeState.NotAnswering -> scheme.error
        ProbeState.Checking, ProbeState.Paused, ProbeState.LimitReached -> scheme.tertiary
        ProbeState.Off -> Color.Transparent
        null -> if (configured) scheme.primary else Color.Transparent
    }
    val hollow = dotColor == Color.Transparent

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "↳",
            fontFamily = mono,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 6.dp),
        )
        Text(
            text = host,
            fontFamily = mono,
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor)
                .border(
                    width = if (hollow) 1.dp else 0.dp,
                    color = scheme.onSurfaceVariant,
                    shape = CircleShape,
                ),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = probe?.let { stringResource(it.labelRes()) } ?: statusLabel,
            fontFamily = mono,
            style = MaterialTheme.typography.labelSmall,
            color = if (probe == ProbeState.NotAnswering) scheme.error else scheme.onSurfaceVariant,
        )
    }
}
