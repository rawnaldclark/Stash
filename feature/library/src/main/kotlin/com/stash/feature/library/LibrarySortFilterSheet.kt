package com.stash.feature.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.stash.core.ui.components.CrispChipRow

/**
 * The single Library "sort & filter" sheet (spec §2) — absorbs the two old
 * permanent chip rows. Sort options apply live; the source/FLAC filter uses the
 * shared [CrispChipRow]. Duration is offered only when the Songs chip is active
 * ([showDuration]). Artists and Albums in Stream only get a SHOW row instead
 * ([showLibraryOnly]): Everything, or only the songs in your library.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibrarySortFilterSheet(
    sortOrder: SortOrder,
    sourceFilter: SourceFilter,
    showDuration: Boolean,
    /** Genre: Songs only, the one list whose rows have an artist with a genre. */
    showGenre: Boolean = false,
    /** The SHOW ONLY section: Songs only, the one tab the source filter narrows. */
    showSourceFilter: Boolean = true,
    /** Off for lists that have no play counts (All Songs). */
    showMostPlayed: Boolean = true,
    showAvailabilityFilter: Boolean = false,
    /** The SHOW section: Artists and Albums in Stream only, Everything or In your library. */
    showLibraryOnly: Boolean = false,
    /** Offer "Cloud" (songs from the user's Dropbox / OneDrive); only when the library has some. */
    showCloudFilter: Boolean = false,
    libraryOnly: Boolean = false,
    onLibraryOnlySelected: (Boolean) -> Unit = {},
    onSortSelected: (SortOrder) -> Unit,
    onFilterSelected: (SourceFilter) -> Unit,
    onDismiss: () -> Unit,
    sheetState: SheetState = rememberModalBottomSheetState(),
) {
    val sorts = buildList {
        add(SortOrder.RECENT to "Recently added")
        add(SortOrder.ALPHABETICAL to "A – Z")
        if (showMostPlayed) add(SortOrder.MOST_PLAYED to "Most played")
        if (showDuration) add(SortOrder.DURATION to "Duration")
        if (showGenre) add(SortOrder.GENRE to stringResource(R.string.library_sort_genre))
    }
    // A saved Genre sort on a tab that has none reads as the Recently added order it falls back to.
    val shownSort = if (sortOrder == SortOrder.GENRE && !showGenre) SortOrder.RECENT else sortOrder
    val filters = buildList {
        add("All" to SourceFilter.ALL)
        add("YouTube" to SourceFilter.YOUTUBE)
        add("Spotify" to SourceFilter.SPOTIFY)
        add("FLAC" to SourceFilter.FLAC)
        add("Non-FLAC" to SourceFilter.NON_FLAC)
        if (showCloudFilter) add("Cloud" to SourceFilter.CLOUD)
        if (showAvailabilityFilter) {
            add("Downloaded" to SourceFilter.DOWNLOADED)
            // Not "Online": that is the mode's name now (Online / Offline, 2026-11-01).
            add("Not downloaded" to SourceFilter.ONLINE)
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(modifier = Modifier.padding(bottom = 28.dp)) {
            Text(
                text = "Sort & filter",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 4.dp),
            )

            SheetLabel("SORT BY")
            sorts.forEach { (order, label) ->
                val selected = order == shownSort
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        // A radio choice to TalkBack (the check icon is decorative), so the
                        // current sort is announced as selected.
                        .selectable(selected = selected, role = Role.RadioButton, onClick = { onSortSelected(order) })
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface,
                    )
                    if (selected) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            if (showGenre) {
                Text(
                    text = stringResource(R.string.library_sort_genre_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 2.dp, bottom = 4.dp),
                )
            }

            if (showSourceFilter) {
                SheetLabel("SHOW ONLY")
                CrispChipRow(
                    chips = filters.map { it.first },
                    selected = filters.first { it.second == sourceFilter }.first,
                    onSelect = { label -> onFilterSelected(filters.first { it.first == label }.second) },
                    modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
                    // Sheet column already pads horizontally — don't add the gutter.
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                )
            }

            if (showLibraryOnly) {
                SheetLabel("SHOW")
                CrispChipRow(
                    chips = listOf(SHOW_EVERYTHING, SHOW_IN_LIBRARY),
                    selected = if (libraryOnly) SHOW_IN_LIBRARY else SHOW_EVERYTHING,
                    onSelect = { label -> onLibraryOnlySelected(label == SHOW_IN_LIBRARY) },
                    modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                )
            }
        }
    }
}

/** The SHOW choices on Artists and Albums (Stream only). */
private const val SHOW_EVERYTHING = "Everything"
private const val SHOW_IN_LIBRARY = "In your library"

@Composable
private fun SheetLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.2.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 20.dp, top = 14.dp, bottom = 4.dp),
    )
}
