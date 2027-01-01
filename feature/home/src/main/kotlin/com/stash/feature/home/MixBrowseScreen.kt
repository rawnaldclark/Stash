package com.stash.feature.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.ui.components.record.MixPicture
import com.stash.core.ui.components.bottomChromePadding
import com.stash.core.ui.components.buttons.IconButton
import com.stash.feature.home.R

/**
 * "See all" browse of one Home mix rail — a full-screen 2-column grid of the
 * rail's mixes. Reached from a rail header's "See all"; tapping a card opens
 * the mix via the shared playlist-detail screen.
 *
 * Uses a fresh [HomeViewModel] scoped to this nav entry; its flows re-derive
 * the rails from the DB, so the rail's list is selected here by [rail].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MixBrowseScreen(
    rail: MixRail,
    onBack: () -> Unit,
    onOpenMix: (Long) -> Unit,
    viewModel: HomeViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val mixes = when (rail) {
        MixRail.MADE_FOR_YOU -> uiState.madeForYou
        MixRail.RADIOS -> uiState.radios
        MixRail.MOOD_DECADES -> uiState.moodDecades
        MixRail.YOUR_MIXES -> uiState.yourMixes
    }
    val title = when (rail) {
        MixRail.MADE_FOR_YOU -> stringResource(R.string.home_section_made_for_you)
        MixRail.RADIOS -> stringResource(R.string.home_section_radios)
        MixRail.MOOD_DECADES -> stringResource(R.string.home_section_mood_decades)
        MixRail.YOUR_MIXES -> stringResource(R.string.home_section_your_mixes)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.home_back),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = bottomChromePadding(16.dp)),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxSize().padding(innerPadding),
        ) {
            items(mixes, key = { it.id }) { m ->
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    MixRailCard(
                        title = m.title,
                        artUrl = m.artUrl,
                        source = m.source,
                        sourceId = m.sourceId,
                        buildState = m.buildState,
                        onClick = { onOpenMix(m.id) },
                        size = MixGridCardSize,
                        favorite = m.pinnedToHomeAt != null,
                        picture = m.feels?.let { feels -> { size -> MixPicture(m.covers, feels, size) } },
                    )
                }
            }
        }
    }
}
