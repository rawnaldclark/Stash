package com.stash.feature.settings

import com.stash.feature.settings.components.settingsTarget
import com.stash.feature.settings.components.SettingsKey
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.media.output.SignalPathExplainer
import com.stash.core.model.DownloadMode
import com.stash.core.model.QualityTier
import com.stash.data.download.shrink.ShrinkLevel
import com.stash.data.download.lossless.LosslessQualityTier
import com.stash.feature.settings.components.SettingsChoice
import com.stash.feature.settings.components.SettingsChoiceSheet
import com.stash.feature.settings.components.SettingsGroupCard
import com.stash.feature.settings.components.SettingsNavRow
import com.stash.feature.settings.components.SettingsScaffold
import com.stash.feature.settings.components.SettingsSectionLabel
import com.stash.feature.settings.components.SettingsToggleRow
import com.stash.feature.settings.components.SettingsValueRow

/** The sheet a quality row on this screen has open. */
private enum class QualitySheet { WIFI, CELLULAR, DOWNLOAD_MODE, FLAC_TIER, YOUTUBE }

/**
 * Settings > Audio & Quality. Short by design: every choice is one row showing
 * its current value (the options, with their sizes, are a tap away in a sheet),
 * and where lossless comes from lives on its own page.
 *
 *  - Streaming: the Lossless switch, Lossless sources, per-network FLAC tier,
 *    Data saver, Prefer Tidal AAC.
 *  - Downloads: the format, and only the switches that format uses, and whether missing tags
 *    are filled in from Apple's catalogue.
 *  - Output: Hi-Res output, Bluetooth codec, Tuning, the Equalizer, Volume boost and Loudness normalization,
 *    with a switch of its own for streamed songs.
 *
 * Every control calls the same [SettingsViewModel] method as before.
 */
@Composable
fun SettingsAudioQualityScreen(
    onBack: () -> Unit,
    onNavigateToBluetoothCodec: () -> Unit = {},
    onNavigateToEqualizer: () -> Unit,
    onNavigateToVolumeBoost: () -> Unit,
    onNavigateToLosslessSources: () -> Unit,
    onNavigateToTidalApp: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val qbdlxExpired by viewModel.qbdlxExpired.collectAsStateWithLifecycle()
    val tidalAacFallback by viewModel.tidalAacFallback.collectAsStateWithLifecycle()
    val flacQualityPicked by viewModel.losslessQualityTierPicked.collectAsStateWithLifecycle()
    val smallerDownloads by viewModel.smallerDownloads.collectAsStateWithLifecycle()
    val preferTidalAacStreaming by viewModel.preferTidalAacStreaming.collectAsStateWithLifecycle()
    val preferCloudCopies by viewModel.preferCloudCopies.collectAsStateWithLifecycle()
    // Only offered once there's a cloud account to have copies in.
    val cloud: com.stash.feature.settings.cloud.CloudStorageViewModel = hiltViewModel()
    val cloudAccounts by cloud.accounts.collectAsStateWithLifecycle()
    val flacViewModel: FlacUpgradeViewModel = hiltViewModel()
    val autoFlacUpgrade by flacViewModel.autoEnabled.collectAsStateWithLifecycle()
    val tagsViewModel: CatalogueTagsViewModel = hiltViewModel()
    val fillMissingTags by tagsViewModel.enabled.collectAsStateWithLifecycle()
    val quotaViewModel: LosslessQuotaViewModel = hiltViewModel()
    val losslessToday by quotaViewModel.line.collectAsStateWithLifecycle()
    var sheet by rememberSaveable { mutableStateOf<QualitySheet?>(null) }

    val lossless = uiState.losslessEnabled
    val mode = uiState.downloadMode
    val dataSaver = uiState.streamingSaveData

    SettingsScaffold(title = stringResource(R.string.settings_audio_quality_title), onBack = onBack, modifier = modifier) {
        // -- Streaming ---------------------------------------------------------
        SettingsSectionLabel(stringResource(R.string.settings_streaming_section))
        val streaming = mutableListOf<@Composable () -> Unit>()
        streaming += {
            SettingsToggleRow(
                title = stringResource(R.string.settings_lossless_title),
                modifier = Modifier.settingsTarget(SettingsKey.LOSSLESS),
                // Three-way, because keying "FLAC" on the toggle alone asserted it
                // for every user with nothing configured (the day-one state).
                subtitle = when {
                    !lossless -> stringResource(R.string.settings_lossless_subtitle_off)
                    qbdlxExpired -> stringResource(R.string.settings_lossless_subtitle_no_source)
                    else -> stringResource(R.string.settings_lossless_subtitle_active)
                },
                checked = lossless,
                onCheckedChange = viewModel::onLosslessEnabledChanged,
            )
        }
        // AAC downloads use the daily allowance too, so the page shows for them as well.
        if (lossless || mode != DownloadMode.OPUS) {
            streaming += {
                SettingsNavRow(
                    title = stringResource(R.string.settings_lossless_sources_title),
                    subtitle = if (qbdlxExpired) {
                        stringResource(R.string.settings_lossless_sources_needs_setup)
                    } else {
                        losslessToday
                    },
                    onClick = onNavigateToLosslessSources,
                )
            }
        }
        streaming += {
            val tidalApp: com.stash.feature.settings.tidal.TidalAppViewModel = hiltViewModel()
            val tidalSetup by tidalApp.setup.collectAsStateWithLifecycle()
            SettingsNavRow(
                title = stringResource(R.string.tidal_app_row),
                modifier = Modifier.settingsTarget(SettingsKey.TIDAL_APP),
                subtitle = stringResource(if (tidalSetup.ready) R.string.tidal_app_row_on else R.string.tidal_app_row_off),
                onClick = onNavigateToTidalApp,
            )
        }
        if (lossless) {
            // Data saver only acts on mobile data (a metered network): Wi-Fi keeps its tier, and
            // the mobile row, which no FLAC follows while it is on, names it and steps aside.
            streaming += {
                SettingsValueRow(
                    title = stringResource(R.string.settings_on_wifi),
                    modifier = Modifier.settingsTarget(SettingsKey.STREAMING_ON_WIFI),
                    value = uiState.streamingWifiTier.shortLabel(),
                    onClick = { sheet = QualitySheet.WIFI },
                )
            }
            streaming += {
                SettingsValueRow(
                    title = stringResource(R.string.settings_on_cellular),
                    modifier = Modifier.settingsTarget(SettingsKey.STREAMING_ON_CELLULAR),
                    value = if (dataSaver) {
                        stringResource(R.string.settings_save_data_title)
                    } else {
                        uiState.streamingCellularTier.shortLabel()
                    },
                    enabled = !dataSaver,
                    onClick = { sheet = QualitySheet.CELLULAR },
                )
            }
        }
        streaming += {
            SettingsToggleRow(
                title = stringResource(R.string.settings_save_data_title),
                modifier = Modifier.settingsTarget(SettingsKey.SAVE_DATA),
                // One sentence, whatever Lossless is: what it changes and where. The streaming
                // details (no FLAC with Lossless on, the lowest lossy quality with it off) live in
                // StreamQualityPolicy; the user needs "smaller on mobile data, downloads unaffected".
                subtitle = stringResource(R.string.settings_data_saver_subtitle),
                checked = dataSaver,
                onCheckedChange = viewModel::onStreamingSaveDataChanged,
            )
        }
        if (lossless) {
            // Only with Lossless on: the Tidal rung is a lossless-relay rung.
            streaming += {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_prefer_tidal_aac_streaming_title),
                    modifier = Modifier.settingsTarget(SettingsKey.PREFER_TIDAL_AAC),
                    subtitle = stringResource(R.string.settings_prefer_tidal_aac_streaming_subtitle),
                    checked = preferTidalAacStreaming,
                    onCheckedChange = viewModel::onPreferTidalAacStreamingChanged,
                )
            }
            // Your own lossless files in cloud storage, before Qobuz or Tidal (#679).
            if (cloud.available && cloudAccounts.isNotEmpty()) {
                streaming += {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_prefer_cloud_copies_title),
                        modifier = Modifier.settingsTarget(SettingsKey.PREFER_CLOUD_COPIES),
                        subtitle = stringResource(R.string.settings_prefer_cloud_copies_subtitle),
                        checked = preferCloudCopies,
                        onCheckedChange = viewModel::onPreferCloudCopiesChanged,
                    )
                }
            }
            // One switch for streaming and downloads. With Lossless downloads it
            // sits with them below; otherwise it is here, for streaming.
            if (mode != DownloadMode.LOSSLESS) {
                streaming += { TidalAacFallbackRow(tidalAacFallback, viewModel::onTidalAacFallbackChanged) }
            }
        }
        streaming += {
            val ownFiles: OwnFilesSettingsViewModel = hiltViewModel()
            val playOwnFilesFirst by ownFiles.playFirst.collectAsStateWithLifecycle()
            SettingsToggleRow(
                title = stringResource(R.string.settings_play_own_files_first_title),
                modifier = Modifier.settingsTarget(SettingsKey.PLAY_OWN_FILES),
                subtitle = stringResource(R.string.settings_play_own_files_first_subtitle),
                checked = playOwnFilesFirst,
                onCheckedChange = ownFiles::setPlayFirst,
            )
        }
        SettingsGroupCard(rows = streaming)

        // -- Downloads ---------------------------------------------------------
        SettingsSectionLabel(stringResource(R.string.settings_downloads_section))
        val downloads = mutableListOf<@Composable () -> Unit>()
        downloads += {
            SettingsValueRow(
                title = stringResource(R.string.settings_download_quality_title),
                modifier = Modifier.settingsTarget(SettingsKey.DOWNLOAD_QUALITY),
                value = stringResource(mode.titleRes()),
                onClick = { sheet = QualitySheet.DOWNLOAD_MODE },
            )
        }
        if (mode == DownloadMode.LOSSLESS) {
            downloads += {
                SettingsValueRow(
                    title = stringResource(R.string.settings_flac_quality_title),
                    modifier = Modifier.settingsTarget(SettingsKey.FLAC_QUALITY),
                    value = smallerDownloads?.downloadsLabel() ?: uiState.losslessQualityTier.shortLabel(),
                    onClick = { sheet = QualitySheet.FLAC_TIER },
                )
            }
            downloads += {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_auto_flac_upgrade_title),
                    modifier = Modifier.settingsTarget(SettingsKey.AUTO_FLAC_UPGRADE),
                    subtitle = stringResource(R.string.settings_auto_flac_upgrade_subtitle),
                    checked = autoFlacUpgrade,
                    onCheckedChange = flacViewModel::setAutoEnabled,
                )
            }
            downloads += { TidalAacFallbackRow(tidalAacFallback, viewModel::onTidalAacFallbackChanged) }
        }
        if (mode == DownloadMode.LOSSLESS || mode == DownloadMode.AAC) {
            downloads += {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_lossy_fallback_title),
                    modifier = Modifier.settingsTarget(SettingsKey.LOSSY_FALLBACK),
                    subtitle = stringResource(
                        if (mode == DownloadMode.AAC) {
                            R.string.settings_lossy_fallback_switch_label_aac
                        } else {
                            R.string.settings_lossy_fallback_switch_label
                        },
                    ),
                    checked = uiState.youtubeFallbackEnabled,
                    onCheckedChange = viewModel::onYoutubeFallbackChanged,
                )
            }
        }
        // The YouTube quality: everything in Opus mode, the last rung of the lossy fallback otherwise.
        if (mode == DownloadMode.OPUS || uiState.youtubeFallbackEnabled) {
            downloads += {
                SettingsValueRow(
                    title = stringResource(R.string.settings_youtube_quality_title),
                    modifier = Modifier.settingsTarget(SettingsKey.YOUTUBE_QUALITY),
                    value = uiState.audioQuality.displayLabel(),
                    onClick = { sheet = QualitySheet.YOUTUBE },
                )
            }
        }
        // Every download mode: the file's missing album, year, track number and genre come from Apple's public catalogue.
        downloads += {
            SettingsToggleRow(
                title = stringResource(R.string.settings_catalogue_tags_title),
                subtitle = stringResource(R.string.settings_catalogue_tags_subtitle),
                checked = fillMissingTags,
                onCheckedChange = tagsViewModel::setEnabled,
            )
        }
        SettingsGroupCard(rows = downloads)

        // -- Output ------------------------------------------------------------
        SettingsSectionLabel(stringResource(R.string.settings_output_section))
        SettingsGroupCard(
            rows = listOf(
                { HiResOutputRow() },
                { BluetoothCodecRow(onClick = onNavigateToBluetoothCodec) },
                { TuningRow() },
                {
                    // Opens the Sound sheet over this screen.
                    SettingsNavRow(
                        title = stringResource(R.string.settings_equalizer_title),
                        onClick = onNavigateToEqualizer,
                        modifier = Modifier.settingsTarget(SettingsKey.EQUALIZER),
                    )
                },
                { com.stash.feature.settings.equalizer.VolumeBoostRow(onClick = onNavigateToVolumeBoost) },
                { com.stash.feature.settings.equalizer.LoudnessRow() },
                { com.stash.feature.settings.equalizer.StreamLoudnessRow() },
            ),
        )
    }

    // Streaming asks a source once, so it can't hold 48 kHz (see LosslessQualityTier): only downloads offer it.
    val tiers = LosslessQualityTier.entries.sortedDescending().filter { it != LosslessQualityTier.HI_RES_48 }
        .map { SettingsChoice(it, it.displayLabel(), it.sizeHint()) }
    val dismiss = { sheet = null }
    when (sheet) {
        QualitySheet.WIFI -> SettingsChoiceSheet(
            title = stringResource(R.string.settings_streaming_on_wifi_title),
            choices = tiers,
            selected = uiState.streamingWifiTier,
            onSelect = viewModel::onStreamingWifiTierChanged,
            onDismiss = dismiss,
        )
        QualitySheet.CELLULAR -> SettingsChoiceSheet(
            title = stringResource(R.string.settings_streaming_on_cellular_title),
            choices = tiers,
            selected = uiState.streamingCellularTier,
            onSelect = viewModel::onStreamingCellularTierChanged,
            onDismiss = dismiss,
        )
        QualitySheet.DOWNLOAD_MODE -> SettingsChoiceSheet(
            title = stringResource(R.string.settings_download_quality_title),
            choices = DownloadMode.entries.map {
                SettingsChoice(it, stringResource(it.titleRes()), stringResource(it.descriptionRes()))
            },
            selected = mode,
            onSelect = viewModel::onDownloadModeChanged,
            onDismiss = dismiss,
        )
        QualitySheet.FLAC_TIER -> FlacQualitySheet(
            tier = uiState.losslessQualityTier,
            smaller = smallerDownloads,
            picked = flacQualityPicked,
            onTier = viewModel::onLosslessQualityTierChanged,
            onSmaller = viewModel::onSmallerDownloadsChanged,
            onDismiss = dismiss,
        )
        QualitySheet.YOUTUBE -> SettingsChoiceSheet(
            title = stringResource(R.string.settings_youtube_quality_title),
            choices = QualityTier.entries.map {
                SettingsChoice(
                    it,
                    it.displayLabel(),
                    stringResource(R.string.settings_audio_quality_bitrate_size, it.bitrateKbps, it.sizeMbPerMinute),
                )
            },
            selected = uiState.audioQuality,
            onSelect = viewModel::onQualityChanged,
            onDismiss = dismiss,
            // Opus is YouTube only, so JioSaavn's rates are nothing to it.
            footer = if (mode == DownloadMode.OPUS) null else stringResource(R.string.settings_download_quality_rates_desc),
        )
        null -> Unit
    }
}

/**
 * The downloads' FLAC quality: each choice is the highest sample rate a download may have, and a
 * plugged-in USB DAC says which one matches it. The last two are smaller than any limit: the song is converted once it is
 * here, as Shrink my library would.
 *
 * @param picked Whether the listener picked [tier]. The default one limits nothing until they
 *   do, which the note says, as it is marked all the same.
 */
@Composable
private fun FlacQualitySheet(
    tier: LosslessQualityTier,
    smaller: ShrinkLevel?,
    picked: Boolean,
    onTier: (LosslessQualityTier) -> Unit,
    onSmaller: (ShrinkLevel) -> Unit,
    onDismiss: () -> Unit,
    output: HiResOutputViewModel = hiltViewModel(),
) {
    val dac by output.dacRates.collectAsStateWithLifecycle()
    val match = dac?.let {
        stringResource(
            R.string.settings_flac_quality_dac,
            it.name,
            SignalPathExplainer.khz(it.maxRateHz),
            LosslessQualityTier.forDac(it.maxRateHz).displayLabel(),
        )
    }
    SettingsChoiceSheet(
        title = stringResource(R.string.settings_flac_quality_title),
        header = if (match == null) null else {
            @Composable {
                Text(
                    text = match,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        choices = LosslessQualityTier.entries.sortedDescending().map { SettingsChoice<Enum<*>>(it, it.displayLabel(), it.sizeHint()) } +
            SettingsChoice<Enum<*>>(ShrinkLevel.LIGHT, ShrinkLevel.LIGHT.downloadsLabel(), stringResource(R.string.settings_lossless_light_hint)) +
            SettingsChoice<Enum<*>>(ShrinkLevel.OPUS, ShrinkLevel.OPUS.downloadsLabel(), stringResource(R.string.settings_lossless_opus_hint)),
        selected = smaller ?: tier,
        onSelect = { if (it is ShrinkLevel) onSmaller(it) else onTier(it as LosslessQualityTier) },
        onDismiss = onDismiss,
        footer = listOfNotNull(
            // MAX holds every rate, picked or not.
            if (picked || smaller != null || tier == LosslessQualityTier.MAX) null else stringResource(R.string.settings_flac_quality_not_picked),
            stringResource(R.string.settings_flac_quality_note),
        ).joinToString("\n\n"),
    )
}

@Composable
private fun TidalAacFallbackRow(checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    SettingsToggleRow(
        title = stringResource(R.string.settings_tidal_aac_fallback_title),
        modifier = Modifier.settingsTarget(SettingsKey.TIDAL_AAC_FALLBACK),
        subtitle = stringResource(R.string.settings_tidal_aac_fallback_subtitle),
        checked = checked,
        onCheckedChange = onCheckedChange,
    )
}

/** The two levels that are no tier, as a choice for new downloads. */
@Composable
private fun ShrinkLevel.downloadsLabel(): String = stringResource(downloadsLabelRes)

/** The name of this level as a choice for new downloads. */
internal val ShrinkLevel.downloadsLabelRes: Int
    get() = if (this == ShrinkLevel.OPUS) R.string.settings_lossless_opus else R.string.shrink_level_light

@Composable
internal fun LosslessQualityTier.displayLabel(): String = when (this) {
    LosslessQualityTier.MAX -> stringResource(R.string.settings_lossless_tier_max)
    LosslessQualityTier.HI_RES -> stringResource(R.string.settings_lossless_tier_hires)
    LosslessQualityTier.HI_RES_48 -> stringResource(R.string.settings_lossless_tier_hires_48)
    LosslessQualityTier.CD -> stringResource(R.string.settings_lossless_tier_cd)
}

/** The tier's name alone, for a row's value ("Hi-Res"); the sheet shows the full label. */
@Composable
internal fun LosslessQualityTier.shortLabel(): String = when (this) {
    LosslessQualityTier.MAX -> stringResource(R.string.settings_lossless_tier_max_short)
    LosslessQualityTier.HI_RES -> stringResource(R.string.settings_lossless_tier_hires_short)
    LosslessQualityTier.HI_RES_48 -> stringResource(R.string.settings_lossless_tier_hires_48_short)
    LosslessQualityTier.CD -> stringResource(R.string.settings_lossless_tier_cd_short)
}

@Composable
internal fun LosslessQualityTier.sizeHint(): String = when (this) {
    LosslessQualityTier.MAX -> stringResource(R.string.settings_lossless_tier_max_hint)
    LosslessQualityTier.HI_RES -> stringResource(R.string.settings_lossless_tier_hires_hint)
    LosslessQualityTier.HI_RES_48 -> stringResource(R.string.settings_lossless_tier_hires_48_hint)
    LosslessQualityTier.CD -> stringResource(R.string.settings_lossless_tier_cd_hint)
}

@Composable
private fun QualityTier.displayLabel(): String = when (this) {
    QualityTier.MAX -> stringResource(R.string.settings_quality_tier_max)
    QualityTier.NORMAL -> stringResource(R.string.settings_quality_tier_normal)
    QualityTier.LOW -> stringResource(R.string.settings_quality_tier_low)
}

private fun DownloadMode.titleRes(): Int = when (this) {
    DownloadMode.LOSSLESS -> R.string.settings_download_mode_lossless
    DownloadMode.AAC -> R.string.settings_download_mode_aac
    DownloadMode.OPUS -> R.string.settings_download_mode_opus
}

private fun DownloadMode.descriptionRes(): Int = when (this) {
    DownloadMode.LOSSLESS -> R.string.settings_download_mode_lossless_desc
    DownloadMode.AAC -> R.string.settings_download_mode_aac_desc
    DownloadMode.OPUS -> R.string.settings_download_mode_opus_desc
}
