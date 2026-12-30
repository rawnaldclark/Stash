package com.stash.feature.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import com.stash.core.ui.components.StashModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
 * shared [CrispChipRow]. The sorts are [sortList]'s own ([SortList.options]): each
 * list offers only orders its rows have, under its own names. Artists in Stream only
 * get a SHOW row too ([showLibraryOnly]): Everything, or only the songs in your
 * library. An artist's page opens it with the sorts alone. Picking FLAC opens a row under it
 * for one sample rate ([flacRates]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibrarySortFilterSheet(
    sortOrder: SortOrder,
    /** Whose sorts the sheet offers, and under which names. */
    sortList: SortList,
    sourceFilter: SourceFilter = SourceFilter.ALL,
    /** The SHOW ONLY section: Songs only, the one tab the source filter narrows. */
    showSourceFilter: Boolean = true,
    showAvailabilityFilter: Boolean = false,
    /** The SHOW section: Artists and Albums in Stream only, Everything or In your library. */
    showLibraryOnly: Boolean = false,
    /** Offer "Cloud" (songs from the user's Dropbox / OneDrive); only when the library has some. */
    showCloudFilter: Boolean = false,
    libraryOnly: Boolean = false,
    onLibraryOnlySelected: (Boolean) -> Unit = {},
    onSortSelected: (SortOrder) -> Unit,
    onFilterSelected: (SourceFilter) -> Unit = {},
    /** Under the FLAC filter: the sample rates to offer, in Hz (see FlacRates.kt). */
    flacRates: List<Int> = emptyList(),
    /** The one picked; null = any. */
    flacRate: Int? = null,
    onFlacRateSelected: (Int?) -> Unit = {},
    onDismiss: () -> Unit,
    title: String = stringResource(R.string.library_sort_sheet_title),
    sheetState: SheetState = rememberModalBottomSheetState(),
) {
    val sorts = sortList.options.map { it to stringResource(sortList.labelRes(it)) }
    val showGenre = SortOrder.GENRE in sortList.options
    val filters = buildList {
        add(stringResource(R.string.library_filter_all) to SourceFilter.ALL)
        add(stringResource(R.string.library_filter_youtube) to SourceFilter.YOUTUBE)
        add(stringResource(R.string.library_filter_spotify) to SourceFilter.SPOTIFY)
        add(stringResource(R.string.library_filter_flac) to SourceFilter.FLAC)
        add(stringResource(R.string.library_filter_non_flac) to SourceFilter.NON_FLAC)
        if (showCloudFilter) add(stringResource(R.string.library_filter_cloud) to SourceFilter.CLOUD)
        if (showAvailabilityFilter) {
            add(stringResource(R.string.library_filter_downloaded) to SourceFilter.DOWNLOADED)
            // Not "Online": that is the mode's name now (Online / Offline, 2026-11-01).
            add(stringResource(R.string.library_filter_not_downloaded) to SourceFilter.ONLINE)
        }
    }

    // The sorts and two rows of chips are taller than a small phone, or a large font size, has room for.
    val scroll = rememberScrollState()
    // The row of rates opens under everything else: a tap on FLAC brings it into view.
    var flacTapped by remember { mutableStateOf(false) }
    LaunchedEffect(flacTapped, scroll.maxValue) {
        if (flacTapped) scroll.animateScrollTo(scroll.maxValue)
    }

    StashModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(modifier = Modifier.verticalScroll(scroll).padding(bottom = 28.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 4.dp),
            )

            SheetLabel(stringResource(R.string.library_sort_by))
            sorts.forEach { (order, label) ->
                val selected = order == sortOrder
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
                SheetLabel(stringResource(R.string.library_sort_show_only))
                CrispChipRow(
                    chips = filters.map { it.first },
                    selected = filters.first { it.second == sourceFilter }.first,
                    onSelect = { label ->
                        val picked = filters.first { it.first == label }.second
                        flacTapped = picked == SourceFilter.FLAC
                        onFilterSelected(picked)
                    },
                    modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
                    // Sheet column already pads horizontally — don't add the gutter.
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                )
            }

            if (showSourceFilter && sourceFilter == SourceFilter.FLAC) {
                // The picked one stays on offer when its last song has gone, so it can be seen and changed.
                val rates = (flacRates + listOfNotNull(flacRate)).distinct()
                val choices: List<Pair<String, Int?>> = buildList {
                    add(stringResource(R.string.library_flac_rate_any) to null)
                    rates.forEach { rate ->
                        val label = if (rate == UNKNOWN_FLAC_RATE) stringResource(R.string.library_flac_rate_unknown)
                        else flacRateLabel(rate)
                        add(label to rate)
                    }
                }
                SheetLabel(stringResource(R.string.library_flac_rate))
                CrispChipRow(
                    chips = choices.map { it.first },
                    selected = choices.first { it.second == flacRate }.first,
                    onSelect = { label -> onFlacRateSelected(choices.first { it.first == label }.second) },
                    modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                )
            }

            if (showLibraryOnly) {
                val showEverything = stringResource(R.string.library_sort_show_everything)
                val showInLibrary = stringResource(R.string.library_sort_show_in_library)
                SheetLabel(stringResource(R.string.library_sort_show))
                CrispChipRow(
                    chips = listOf(showEverything, showInLibrary),
                    selected = if (libraryOnly) showInLibrary else showEverything,
                    onSelect = { label -> onLibraryOnlySelected(label == showInLibrary) },
                    modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                )
            }
        }
    }
}

@Composable
private fun SheetLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.2.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 20.dp, top = 14.dp, bottom = 4.dp),
    )
}
