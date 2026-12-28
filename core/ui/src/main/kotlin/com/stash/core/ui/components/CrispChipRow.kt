package com.stash.core.ui.components

import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.remember
import com.stash.core.ui.ambient.LocalAlbumChrome
import com.stash.core.ui.theme.StashTheme

/**
 * A horizontal, scrollable row of filter chips (Premium Crisp, spec §3 / mock C).
 *
 * Data-agnostic: renders [chips], marks [selected] as active, and reports taps
 * via [onSelect]. The active chip is filled with the primary accent; inactive
 * chips use the elevated glass surface. Selection *logic* lives in the caller —
 * this component only paints and reports.
 *
 * @param chips    Ordered chip labels to render.
 * @param selected The currently-active label (matched by value).
 * @param onSelect Called with the tapped label.
 * @param contentPadding Applied *inside* the scrollable content (like LazyRow's
 *   contentPadding), so the first chip starts on the 20dp header gutter while
 *   scrolled chips still bleed edge-to-edge. Sheets pass 0 — their container
 *   already pads.
 * @param scale    Grows each chip's padding, corner, gap and text together (Library's tab chips
 *   use 1.15); 1 keeps the standard size.
 */
@Composable
fun CrispChipRow(
    chips: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = 20.dp),
    scale: Float = 1f,
) {
    val extendedColors = StashTheme.extendedColors
    val chrome = LocalAlbumChrome.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(contentPadding),
        horizontalArrangement = Arrangement.spacedBy(6.dp * scale),
    ) {
        chips.forEach { chip ->
            val isActive = chip == selected
            val source = remember { MutableInteractionSource() }
            val shape = RoundedCornerShape(16.dp * scale)
            Surface(
                onClick = { onSelect(chip) },
                // The active chip was shown by colour alone: TalkBack read every chip as just
                // "Songs, button". Exposing selected makes it say which one is on.
                modifier = Modifier.semantics { this.selected = isActive },
                interactionSource = source,
                shape = shape,
                color = if (isActive) {
                    chrome.accent
                } else {
                    extendedColors.elevatedSurface
                },
            ) {
                val labelStyle = MaterialTheme.typography.labelSmall
                Text(
                    text = chip,
                    style = labelStyle.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontSize = labelStyle.fontSize * scale,
                        lineHeight = labelStyle.lineHeight * scale,
                    ),
                    color = if (isActive) {
                        chrome.onAccent
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.tvFocusRingOf(source, shape).padding(horizontal = 13.dp * scale, vertical = 6.dp * scale),
                )
            }
        }
    }
}
