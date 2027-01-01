package com.stash.feature.settings

import com.stash.core.ui.components.tvSliderNavigation
import com.stash.feature.settings.components.settingsTarget
import com.stash.feature.settings.components.SettingsKey
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.ui.unit.dp
import com.stash.core.data.prefs.LyricsSourcePreference
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.common.constants.StashConstants
import com.stash.core.data.radio.RadioEngineId
import com.stash.core.data.prefs.OtherAppSound
import com.stash.core.data.radio.v2.RadioDepth
import com.stash.core.media.R as MediaR
import com.stash.core.ui.R as UiR
import com.stash.feature.settings.R
import com.stash.feature.settings.components.SettingsChoice
import com.stash.feature.settings.components.SettingsChoiceSheet
import com.stash.feature.settings.components.SettingsGroupCard
import com.stash.feature.settings.components.SettingsRowPadH
import com.stash.feature.settings.components.SettingsRowPadV
import com.stash.feature.settings.components.SettingsScaffold
import com.stash.feature.settings.components.SettingsSectionLabel
import com.stash.feature.settings.components.SettingsSegmented
import com.stash.feature.settings.components.SettingsToggleRow
import com.stash.feature.settings.components.SettingsValueRow
import kotlin.math.roundToInt

/**
 * The Playback spoke of the hub-and-spoke Settings redesign.
 *
 * This re-homes the original `StashConstants.STREAMING_ENGINE_ENABLED` block from
 * the monolithic `SettingsScreen.kt`: the Online/Offline mode picker plus the
 * streaming toggles (cellular, plus the debug-only test switches). This is a
 * behavior-preserving relocation + restyle — every control calls the SAME
 * [SettingsViewModel] method the old screen used; no logic is changed.
 */
@Composable
fun SettingsPlaybackScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel = hiltViewModel(),
    lyricsViewModel: LyricsSettingsViewModel = hiltViewModel(),
    translationViewModel: LyricsTranslationSettingsViewModel = hiltViewModel(),
) {
    val lyricsTranslation by translationViewModel.state.collectAsStateWithLifecycle()
    var translateIntoSheetOpen by remember { mutableStateOf(false) }
    val lyricsSourcePreference by lyricsViewModel.sourcePreference.collectAsStateWithLifecycle()
    val lyricsRecheckState by lyricsViewModel.recheckState.collectAsStateWithLifecycle()
    val streamingEnabled by viewModel.streamingEnabled.collectAsStateWithLifecycle()
    val streamOnCellular by viewModel.streamOnCellular.collectAsStateWithLifecycle()
    val forceYouTubeFallback by viewModel.forceYouTubeFallback.collectAsStateWithLifecycle()
    val forceQbdlxOnly by viewModel.forceQbdlxOnly.collectAsStateWithLifecycle()
    val skipQobuz by viewModel.skipQobuz.collectAsStateWithLifecycle()
    // Gates developer instruments out of release builds. Read from the installed
    // app's own flags rather than a module BuildConfig: it is the actual property we
    // care about ("is this a debuggable install"), and it needs no build-file change.
    val context = LocalContext.current
    val isDebuggableBuild = remember(context) {
        context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    }
    val songTapRadio by viewModel.songTapRadio.collectAsStateWithLifecycle()
    val autoplayRadioEnabled by viewModel.autoplayRadioEnabled.collectAsStateWithLifecycle()
    val radioEngine by viewModel.radioEngine.collectAsStateWithLifecycle()
    val radioEngineOptions by viewModel.radioEngineOptions.collectAsStateWithLifecycle()
    var radioEngineSheetOpen by remember { mutableStateOf(false) }
    val radioStartAtOnce by viewModel.radioStartAtOnce.collectAsStateWithLifecycle()
    val radioReach by viewModel.radioReach.collectAsStateWithLifecycle()
    var radioReachSheetOpen by remember { mutableStateOf(false) }
    // Reach is Stash's own: the other engines have no such choice (the Start a radio sheet hides it for them too). A
    // build with one engine has only Stash's, whatever an older choice says.
    val reachApplies = radioEngine == RadioEngineId.STASH || radioEngineOptions.size <= 1
    val crossfadeEnabled by viewModel.crossfadeEnabled.collectAsStateWithLifecycle()
    val crossfadeDurationMs by viewModel.crossfadeDurationMs.collectAsStateWithLifecycle()
    val headphoneResumeOnReconnect by viewModel.headphoneResumeOnReconnect.collectAsStateWithLifecycle()
    val otherAppSound by viewModel.otherAppSound.collectAsStateWithLifecycle()
    var otherAppSoundSheetOpen by remember { mutableStateOf(false) }

    SettingsScaffold(title = stringResource(R.string.settings_playback_title), onBack = onBack, modifier = modifier) {
        if (StashConstants.STREAMING_ENGINE_ENABLED) {
            SettingsSectionLabel(stringResource(R.string.settings_streaming_section))
            SettingsGroupCard(
                rows = buildList {
                    add {
                        Column(modifier = Modifier.settingsTarget(SettingsKey.ONLINE_OR_OFFLINE).padding(10.dp)) {
                            SettingsSegmented(
                                options = listOf(
                                    stringResource(R.string.settings_mode_online),
                                    stringResource(R.string.settings_mode_offline),
                                ),
                                selectedIndex = if (streamingEnabled) 0 else 1,
                                onSelect = { viewModel.onStreamingToggle(it == 0) },
                            )
                            // What the picked mode does, in the same words as the tiles in the
                            // Online/Offline sheet (core/ui strings, so the two can't drift).
                            Text(
                                text = stringResource(
                                    if (streamingEnabled) UiR.string.mode_online_caption else UiR.string.mode_offline_caption,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp),
                            )
                        }
                    }
                    add {
                        SettingsToggleRow(
                            title = stringResource(R.string.settings_stream_on_cellular_title),
                            modifier = Modifier.settingsTarget(SettingsKey.STREAM_ON_CELLULAR),
                            subtitle = stringResource(R.string.settings_stream_on_cellular_desc),
                            checked = streamOnCellular,
                            onCheckedChange = viewModel::onStreamOnCellularToggle,
                        )
                    }
                    // Force-Qobuz is a DEVELOPER instrument and is debug-only below.
                    // Shipping one of these cost a real outage: a force toggle left on
                    // in a release install silently disabled lossless, and the hunt for
                    // it went as far as dex-dumping the APK. Users never see a switch
                    // whose only effect is to break their audio.
                    if (isDebuggableBuild) {
                        add {
                            SettingsToggleRow(
                                title = stringResource(R.string.settings_force_qobuz_debug_title),
                                subtitle = stringResource(R.string.settings_force_qobuz_debug_desc),
                                checked = forceQbdlxOnly,
                                onCheckedChange = viewModel::setForceQbdlxOnly,
                            )
                        }
                        // Same debug-only gate: Qobuz answers almost every track, so this
                        // is the only way to watch Tidal serve a stream or a download.
                        add {
                            SettingsToggleRow(
                                title = stringResource(R.string.settings_skip_qobuz_debug_title),
                                subtitle = stringResource(R.string.settings_skip_qobuz_debug_desc),
                                checked = skipQobuz,
                                onCheckedChange = viewModel::setSkipQobuz,
                            )
                        }
                        // Debug only (2026-11-13): as a user setting it was left on and cost people FLAC.
                        add {
                            SettingsToggleRow(
                                title = stringResource(R.string.settings_force_youtube_debug_title),
                                subtitle = stringResource(R.string.settings_force_youtube_debug_desc),
                                checked = forceYouTubeFallback,
                                onCheckedChange = viewModel::setForceYouTubeFallback,
                            )
                        }
                    }
                },
            )
        } else {
            Text(
                text = stringResource(R.string.settings_streaming_unavailable),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // Autoplay and crossfade apply to streamed and downloaded tracks alike, so
        // they sit outside the streaming-engine gate.
        SettingsSectionLabel(stringResource(R.string.settings_playing_section))
        SettingsGroupCard(
            rows = buildList {
                // The queue's end seeds a song radio (streams, so it needs a connection).
                add {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_autoplay_radio_title),
                        modifier = Modifier.settingsTarget(SettingsKey.AUTOPLAY_RADIO),
                        subtitle = stringResource(R.string.settings_autoplay_radio_desc),
                        checked = autoplayRadioEnabled,
                        onCheckedChange = viewModel::onAutoplayRadioToggle,
                    )
                }
                add {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_song_tap_radio_title),
                        modifier = Modifier.settingsTarget(SettingsKey.SONG_TAP_RADIO),
                        subtitle = stringResource(R.string.settings_song_tap_radio_desc),
                        checked = songTapRadio,
                        onCheckedChange = viewModel::onSongTapRadioToggle,
                    )
                }
                // Which engine "Start radio" and autoplay use. Sits with autoplay because it
                // shapes exactly the stations autoplay builds; absent when this build has only
                // one engine, since there would be nothing to choose.
                if (radioEngineOptions.size > 1) {
                    add {
                        SettingsValueRow(
                            title = stringResource(R.string.settings_radio_engine_title),
                            // A search for Radio reach lands here while another engine is chosen: this is why it's hidden.
                            modifier = if (reachApplies) Modifier else Modifier.settingsTarget(SettingsKey.RADIO_REACH),
                            subtitle = stringResource(R.string.settings_radio_engine_desc),
                            value = stringResource(radioEngine.labelRes()),
                            onClick = { radioEngineSheetOpen = true },
                        )
                    }
                }
                // Every radio button starts the station at once, with the engine above and the reach below. Shown with
                // one engine too: it is about the sheet, not the choice of engine.
                add {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_radio_start_at_once_title),
                        modifier = Modifier.settingsTarget(SettingsKey.RADIO_START_AT_ONCE),
                        subtitle = stringResource(R.string.settings_radio_start_at_once_desc),
                        checked = radioStartAtOnce,
                        onCheckedChange = viewModel::onRadioStartAtOnceToggle,
                    )
                }
                if (reachApplies) {
                    add {
                        SettingsValueRow(
                            title = stringResource(R.string.settings_radio_reach_title),
                            modifier = Modifier.settingsTarget(SettingsKey.RADIO_REACH),
                            subtitle = stringResource(R.string.settings_radio_reach_desc),
                            value = stringResource(radioReach.labelRes()),
                            onClick = { radioReachSheetOpen = true },
                        )
                    }
                }
                add {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_crossfade_title),
                        modifier = Modifier.settingsTarget(SettingsKey.CROSSFADE),
                        subtitle = stringResource(R.string.settings_crossfade_desc),
                        checked = crossfadeEnabled,
                        onCheckedChange = viewModel::onCrossfadeToggle,
                    )
                }
                if (crossfadeEnabled) {
                    add {
                        CrossfadeDurationRow(
                            seconds = (crossfadeDurationMs / 1000L).toInt().coerceIn(1, 12),
                            onSecondsChange = { viewModel.onCrossfadeDurationChange(it * 1000L) },
                        )
                    }
                }
            },
        )

        SettingsSectionLabel(stringResource(R.string.settings_other_apps_section))
        SettingsGroupCard(
            rows = listOf {
                SettingsValueRow(
                    title = stringResource(R.string.settings_other_app_sound_title),
                    modifier = Modifier.settingsTarget(SettingsKey.OTHER_APP_SOUND),
                    subtitle = stringResource(R.string.settings_other_app_sound_desc),
                    value = stringResource(otherAppSound.labelRes()),
                    onClick = { otherAppSoundSheetOpen = true },
                )
            },
        )

        SettingsSectionLabel(stringResource(R.string.settings_headphones_section))
        SettingsGroupCard(
            rows = listOf {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_headphone_resume_on_reconnect_title),
                    modifier = Modifier.settingsTarget(SettingsKey.HEADPHONE_RESUME),
                    subtitle = stringResource(R.string.settings_headphone_resume_on_reconnect_desc),
                    checked = headphoneResumeOnReconnect,
                    onCheckedChange = viewModel::onHeadphoneResumeOnReconnectToggle,
                )
            },
        )

        SettingsSectionLabel(stringResource(R.string.settings_lyrics_section))
        val lrcOnly = lyricsSourcePreference == LyricsSourcePreference.LRC_ONLY
        SettingsGroupCard(
            rows = buildList {
                add {
                    Column(modifier = Modifier.settingsTarget(SettingsKey.LYRICS).padding(10.dp)) {
                        SettingsSegmented(
                            options = listOf(
                                stringResource(R.string.settings_lyrics_apple_music),
                                stringResource(R.string.settings_lyrics_lrc_only),
                            ),
                            selectedIndex = if (lrcOnly) 1 else 0,
                            onSelect = {
                                lyricsViewModel.setSourcePreference(
                                    if (it == 1) LyricsSourcePreference.LRC_ONLY else LyricsSourcePreference.APPLE_MUSIC,
                                )
                            },
                        )
                        Text(
                            text = stringResource(
                                if (lrcOnly) R.string.settings_lyrics_lrc_only_desc else R.string.settings_lyrics_apple_music_desc,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 5.dp, end = 5.dp, top = 8.dp),
                        )
                    }
                }
                // The one way to walk the whole library for word-synced lyrics: user-started,
                // never automatic. Hidden under LRC-only, where there is nothing word-synced to find.
                if (!lrcOnly) {
                    add {
                        LyricsRecheckRow(
                            state = lyricsRecheckState,
                            onStart = lyricsViewModel::startRecheck,
                            onCancel = lyricsViewModel::cancelRecheck,
                        )
                    }
                }
                addAll(
                    lyricsTranslationRows(
                        state = lyricsTranslation,
                        onTurn = translationViewModel::turn,
                        onPickLanguage = { translateIntoSheetOpen = true },
                        onRemove = translationViewModel::remove,
                    ),
                )
            },
        )

        // Stash follows Android's Battery Saver by itself (D19): no switch, one line saying so.
        Text(
            text = stringResource(R.string.settings_battery_saver_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.settingsTarget(SettingsKey.BATTERY_SAVER).padding(start = 4.dp, end = 4.dp, top = 12.dp),
        )
    }

    if (translateIntoSheetOpen) {
        LyricsTranslationLanguageSheet(
            state = lyricsTranslation,
            onPick = translationViewModel::setInto,
            onDismiss = { translateIntoSheetOpen = false },
        )
    }

    if (radioEngineSheetOpen) {
        SettingsChoiceSheet(
            title = stringResource(R.string.settings_radio_engine_title),
            // Only the engines this build has: a build without the YouTube Music module has
            // nothing to offer here. An engine that can't serve yet stays listed but can't be
            // picked, with the reason on the row — a listener looking for it needs to know why
            // it isn't there rather than wonder whether they imagined it.
            choices = radioEngineOptions.map { option ->
                SettingsChoice(
                    value = option.id,
                    title = stringResource(option.id.labelRes()),
                    subtitle = if (option.available) {
                        stringResource(option.id.descriptionRes())
                    } else {
                        stringResource(R.string.settings_radio_engine_connect_first)
                    },
                    enabled = option.available,
                )
            },
            selected = radioEngine,
            onSelect = viewModel::onRadioEngineChange,
            onDismiss = { radioEngineSheetOpen = false },
        )
    }

    if (otherAppSoundSheetOpen) {
        SettingsChoiceSheet(
            title = stringResource(R.string.settings_other_app_sound_title),
            choices = OtherAppSound.entries.map { choice ->
                SettingsChoice(value = choice, title = stringResource(choice.labelRes()), subtitle = stringResource(choice.noteRes()))
            },
            selected = otherAppSound,
            onSelect = viewModel::onOtherAppSoundChange,
            onDismiss = { otherAppSoundSheetOpen = false },
        )
    }

    if (radioReachSheetOpen) {
        SettingsChoiceSheet(
            title = stringResource(R.string.settings_radio_reach_title),
            // The Start a radio sheet's own words for the three (core:media's strings, shared by both).
            choices = RadioDepth.entries.map { reach ->
                SettingsChoice(value = reach, title = stringResource(reach.labelRes()), subtitle = stringResource(reach.noteRes()))
            },
            selected = radioReach,
            onSelect = viewModel::onRadioReachChange,
            onDismiss = { radioReachSheetOpen = false },
        )
    }
}

@StringRes
private fun RadioDepth.labelRes(): Int = when (this) {
    RadioDepth.CLOSE -> MediaR.string.radio_depth_close
    RadioDepth.MIXED -> MediaR.string.radio_depth_mixed
    RadioDepth.FAR -> MediaR.string.radio_depth_far
}

@StringRes
private fun RadioDepth.noteRes(): Int = when (this) {
    RadioDepth.CLOSE -> MediaR.string.radio_depth_close_note
    RadioDepth.MIXED -> MediaR.string.radio_depth_mixed_note
    RadioDepth.FAR -> MediaR.string.radio_depth_far_note
}

@StringRes
private fun RadioEngineId.labelRes(): Int = when (this) {
    RadioEngineId.STASH -> R.string.settings_radio_engine_stash
    RadioEngineId.CLASSIC -> R.string.settings_radio_engine_classic
    RadioEngineId.YOUTUBE_MUSIC -> R.string.settings_radio_engine_youtube_music
}

@StringRes
private fun RadioEngineId.descriptionRes(): Int = when (this) {
    RadioEngineId.STASH -> R.string.settings_radio_engine_stash_desc
    RadioEngineId.CLASSIC -> R.string.settings_radio_engine_classic_desc
    RadioEngineId.YOUTUBE_MUSIC -> R.string.settings_radio_engine_youtube_music_desc
}

/**
 * Duration slider row for the Crossfade section: 1–12 s in whole-second steps
 * (Material [Slider] `steps` counts internal stops, so 10 → 12 positions).
 * Stateless; the caller owns persistence.
 */
@Composable
private fun CrossfadeDurationRow(
    seconds: Int,
    onSecondsChange: (Int) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = SettingsRowPadH, vertical = SettingsRowPadV),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.settings_crossfade_duration_label),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = pluralStringResource(R.plurals.settings_crossfade_duration_seconds, seconds, seconds),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = seconds.toFloat(),
            onValueChange = { onSecondsChange(it.roundToInt()) },
            valueRange = 1f..12f,
            steps = 10,
            modifier = Modifier.tvSliderNavigation(),
            colors = SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primary,
                inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant,
            ),
        )
    }
}

@StringRes
private fun OtherAppSound.labelRes(): Int = when (this) {
    OtherAppSound.LOWER -> R.string.settings_other_app_sound_lower
    OtherAppSound.PAUSE -> R.string.settings_other_app_sound_pause
    OtherAppSound.KEEP -> R.string.settings_other_app_sound_keep
}

@StringRes
private fun OtherAppSound.noteRes(): Int = when (this) {
    OtherAppSound.LOWER -> R.string.settings_other_app_sound_lower_desc
    OtherAppSound.PAUSE -> R.string.settings_other_app_sound_pause_desc
    OtherAppSound.KEEP -> R.string.settings_other_app_sound_keep_desc
}
