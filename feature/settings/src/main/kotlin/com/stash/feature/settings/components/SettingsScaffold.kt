package com.stash.feature.settings.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.stash.core.ui.components.bottomChromePadding
import com.stash.core.ui.components.buttons.IconButton
import com.stash.feature.settings.R

/**
 * Shared frame for Settings sub-screens: a back-chevron top bar with a title,
 * above a vertically scrolling content column. The [content] slot is laid out
 * in a [ColumnScope] with [SettingsGroupGap] spacing between children.
 * [scrollState] scrolls the content; pass one to scroll it from the screen
 * (Home layout's drag scrolls the page when a row is held near an edge).
 */
@Composable
fun SettingsScaffold(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    /** The search entry for this page itself ("Equalizer", "Add-ons"): its title row is the row search lands on. */
    pageKey: SettingsKey? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val focusHost = rememberSettingsFocusHost(scrollState)
    ProvideSettingsFocusHost(focusHost) {
    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = (if (pageKey != null) Modifier.settingsTarget(pageKey) else Modifier)
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.Rounded.ChevronLeft,
                    contentDescription = stringResource(R.string.settings_back),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .settingsViewport(focusHost)
                .verticalScroll(scrollState)
                .padding(horizontal = 16.dp)
                // Edge to edge under the glass mini player + tab bar.
                .padding(bottom = bottomChromePadding()),
            verticalArrangement = Arrangement.spacedBy(SettingsGroupGap),
            content = content,
        )
    }
    }
}
