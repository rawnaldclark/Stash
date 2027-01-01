package com.stash.app.navigation
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material3.ripple
import com.stash.core.ui.components.tvSideList

internal val TvRailWidth = 224.dp

/**
 * The tabs down the left side of a TV. [onPlayer] opens Now Playing; null while no song is loaded, as the mini player hides
 * then. Coming here from a page lands on [tab], the page's own, rather than on whichever tab is level with it. [pageHasIt]
 * and [intoPage] as [tvSideList] has them.
 */
@Composable
internal fun StashTvRail(currentRoute: String?, tab: TopLevelDestination?, onNavigate: (TopLevelDestination) -> Unit, onPlayer: (() -> Unit)?, pageHasIt: () -> Boolean, intoPage: () -> Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val tabFocus = remember { FocusRequester() }
    val landing = tab ?: TopLevelDestination.entries.first()
    Column(modifier.tvSideList(tabFocus, pageHasIt, intoPage).width(TvRailWidth).fillMaxHeight().background(colors.surfaceContainer).padding(horizontal = 12.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("stash TV", color = colors.primary, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(12.dp))
        TopLevelDestination.entries.forEach { dest ->
            TvRailItem(
                stringResource(dest.label),
                currentRoute == dest.route::class.qualifiedName,
                { onNavigate(dest) },
                if (dest == landing) Modifier.focusRequester(tabFocus) else Modifier,
            ) {
                Icon(dest.selectedIcon, contentDescription = null, modifier = Modifier.size(24.dp))
            }
        }
        Spacer(Modifier.weight(1f))
        if (onPlayer != null) TvRailItem(stringResource(com.stash.app.R.string.tv_now_playing), false, onPlayer) { Text("♫") }
    }
}
@Composable
private fun TvRailItem(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, icon: @Composable () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(28.dp)
    val fill = when { focused -> colors.primary; selected -> colors.secondaryContainer; else -> Color.Transparent }
    val ink = when { focused -> colors.onPrimary; selected -> colors.onSecondaryContainer; else -> colors.onSurfaceVariant }
    Row(modifier.fillMaxWidth().height(52.dp).onFocusChanged { focused = it.isFocused }.background(fill, shape).border(2.dp, if (focused) colors.onSurface else Color.Transparent, shape).clickable(interactionSource = null, indication = ripple(), onClick = onClick).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CompositionLocalProvider(LocalContentColor provides ink) { icon() }
        Text(label, color = ink, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
