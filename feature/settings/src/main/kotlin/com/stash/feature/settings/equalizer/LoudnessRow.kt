package com.stash.feature.settings.equalizer

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.stash.core.data.audio.LoudnessProgressStore
import com.stash.core.media.equalizer.LoudnessController
import com.stash.feature.settings.R
import com.stash.feature.settings.components.SettingsKey
import com.stash.feature.settings.components.SettingsToggleRow
import com.stash.feature.settings.components.SettingsValueRow
import com.stash.feature.settings.components.settingsTarget
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/**
 * Loudness normalization's switch, and the measuring still to do for it (the backfill worker's progress); the volume
 * boost as its row says it.
 */
data class LoudnessUiState(
    val enabled: Boolean = true,
    val boostDb: Float = 0f,
    val backfillRemaining: Int = 0,
    val backfillTotal: Int = 0,
)

@HiltViewModel
class LoudnessViewModel @Inject constructor(
    private val loudnessController: LoudnessController,
    loudnessProgressStore: LoudnessProgressStore,
) : ViewModel() {
    val uiState: StateFlow<LoudnessUiState> = combine(
        loudnessController.state,
        loudnessProgressStore.flow,
    ) { settings, progress ->
        LoudnessUiState(
            enabled = settings.enabled,
            boostDb = settings.boostDb,
            backfillRemaining = progress.remaining,
            backfillTotal = progress.total,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LoudnessUiState())

    fun setEnabled(enabled: Boolean) = loudnessController.setEnabled(enabled)
}

/** Settings › Audio & Quality › Output: Volume boost and where it stands; opens the Sound sheet at its slider. */
@Composable
fun VolumeBoostRow(onClick: () -> Unit, viewModel: LoudnessViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    SettingsValueRow(
        title = stringResource(R.string.sound_boost),
        value = boostText(state.boostDb),
        onClick = onClick,
        modifier = Modifier.settingsTarget(SettingsKey.VOLUME_BOOST),
    )
}

/**
 * Settings › Audio & Quality › Output: Loudness normalization (it was on the Equalizer screen; the Sound sheet is the
 * equalizer alone). While songs are still being measured, how many and when the rest are.
 */
@Composable
fun LoudnessRow(viewModel: LoudnessViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    SettingsToggleRow(
        title = stringResource(R.string.settings_loudness_title),
        subtitle = stringResource(R.string.settings_equalizer_loudness_desc),
        checked = state.enabled,
        onCheckedChange = viewModel::setEnabled,
        modifier = Modifier.settingsTarget(SettingsKey.LOUDNESS),
        supporting = if (state.enabled && state.backfillRemaining > 0) {
            { BackfillProgress(remaining = state.backfillRemaining, total = state.backfillTotal) }
        } else {
            null
        },
    )
}

@Composable
private fun BackfillProgress(remaining: Int, total: Int) {
    val done = (total - remaining).coerceAtLeast(0)
    val progress = if (total > 0) done.toFloat() / total.toFloat() else 0f
    Column(Modifier.fillMaxWidth()) {
        Spacer(Modifier.height(8.dp))
        Text(
            text = pluralStringResource(R.plurals.settings_equalizer_loudness_backfill_progress, total, done, total),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(6.dp))
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.settings_equalizer_loudness_charging_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
