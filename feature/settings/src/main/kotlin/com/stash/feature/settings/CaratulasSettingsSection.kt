package com.stash.feature.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.data.prefs.CaratulasTransitions
import com.stash.core.data.prefs.caratulasAnimationMs
import com.stash.core.data.prefs.caratulasMasterActive
import com.stash.feature.settings.components.SettingsGroupCard
import com.stash.feature.settings.components.SettingsKey
import com.stash.feature.settings.components.SettingsRowPadH
import com.stash.feature.settings.components.SettingsRowPadV
import com.stash.feature.settings.components.SettingsSectionLabel
import com.stash.feature.settings.components.SettingsToggleRow
import com.stash.feature.settings.components.SettingsValueRow
import com.stash.feature.settings.components.settingsTarget

/**
 * Settings > Appearance > Album covers: the cover hand-over between songs.
 *
 * The Deshacer row comes first (punto 1): one tap brings back exactly the state before the
 * last change made here or in the transition picker — the pick, any switch, the whole
 * snapshot — and it grays out while there is nothing to undo.
 *
 * The master switch next — cover animations, fully independent of the audio crossfade. Off,
 * and every transition option below sits grayed out and inert: the app does not animate its
 * cover even while the crossfade stays on; the listener can silence the animations without
 * touching the blend the ear hears. The widgets-and-system surfaces are no longer animated
 * AT ALL (punto 5): the widget, the floating island, the control centre and KLWP take each
 * new cover directly and reliably, so their old switch left the section with the feature.
 *
 * Under the master: the in-app switch, and the keep-transitions-without-crossfade toggle (no
 * filler text under it): the hand-over keeps running at its 2 s default while crossfade is
 * off; while crossfade is on it grays out, because there is nothing left for it to keep. The
 * transition's duration is not a knob here: with crossfade on the animation runs at two
 * thirds of the crossfade's own time, and the note under the rows says so, live. With the
 * master on but crossfade off and the keep option off as well, the transition-dependent
 * controls gray out — the picker stops answering — and the note explains the pause.
 *
 * La fila del selector (rama `transiciones`) vive en esta misma tarjeta: la única transición
 * global que reproduce cada superficie, elegida del catálogo agrupado por sus cuatro familias
 * — con los cuatro bloques de parejas bidireccionales (punto 2) — y probada en vivo en su
 * hoja inferior.
 */
@Composable
internal fun CaratulasSettingsSection(viewModel: CaratulasSettingsViewModel = hiltViewModel()) {
    val master by viewModel.master.collectAsStateWithLifecycle()
    val inApp by viewModel.inApp.collectAsStateWithLifecycle()
    val crossfadeOn by viewModel.crossfadeEnabled.collectAsStateWithLifecycle()
    val keepWithout by viewModel.keepWithout.collectAsStateWithLifecycle()
    val crossfadeMs by viewModel.durationMs.collectAsStateWithLifecycle()
    val canUndo by viewModel.canUndo.collectAsStateWithLifecycle()

    // The hand-over runs while the master says so AND there is a timing source — the
    // crossfade's own blend, or the keep option at its 2 s default; otherwise every
    // transition-dependent control is dead weight and grays out.
    val transitionsPlay = caratulasMasterActive(master, crossfadeOn, keepWithout)
    val crossfadeSeconds = ((crossfadeMs + 500L) / 1000L).toInt().coerceIn(1, 12)
    val animationMs = caratulasAnimationMs(crossfadeOn, crossfadeMs)
    val animationSeconds = ((animationMs + 500L) / 1000L).toInt().coerceIn(1, 8)

    SettingsSectionLabel(stringResource(R.string.settings_caratulas_section))
    SettingsGroupCard(
        rows = buildList {
            // El Deshacer (punto 1), construido desde cero: el último cambio de esta sección
            // — la transición elegida o cualquier interruptor — vuelve atrás de un toque, sin
            // perder el resto. Atenuado mientras no haya nada que deshacer.
            add {
                SettingsValueRow(
                    title = stringResource(R.string.settings_caratulas_undo_title),
                    subtitle = stringResource(R.string.settings_caratulas_undo_desc),
                    value = if (canUndo) stringResource(R.string.settings_caratulas_undo_ready) else "",
                    enabled = canUndo,
                    onClick = viewModel::undo,
                )
            }
            add {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_caratulas_master_title),
                    modifier = Modifier.settingsTarget(SettingsKey.CARATULAS),
                    subtitle = stringResource(R.string.settings_caratulas_master_desc),
                    checked = master,
                    onCheckedChange = viewModel::onMasterToggle,
                )
            }
            // Off goes the master, off goes everything under it: grayed and inert, never a
            // half-alive row — but the rows stay visible, so what the master governs stays legible.
            add {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_caratulas_in_app_title),
                    subtitle = stringResource(R.string.settings_caratulas_in_app_desc),
                    checked = inApp,
                    enabled = master,
                    onCheckedChange = viewModel::onInAppToggle,
                )
            }
            // Las superficies de widgets y sistema ya no se animan (punto 5): su antiguo
            // interruptor salió de la sección junto con la función — las portadas ahí entran
            // directas y fiables, sin relevo que las trabe ni las oculte.
            // La opción exclusiva del modo sin crossfade (rama `configuracion`): sin texto de
            // relleno debajo — el título y el interruptor, nada más. Con el crossfade activo se
            // atenúa: no hay nada que mantener, la animación ya corre a 2/3 del crossfade.
            add {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_caratulas_keep_title),
                    checked = keepWithout,
                    enabled = master && !crossfadeOn,
                    onCheckedChange = viewModel::onKeepWithoutToggle,
                )
            }
            // La transición en sí (rama `transiciones`): una transición global para cada
            // superficie, elegida del catálogo agrupado por sus cuatro familias y probada
            // en vivo en la hoja. Se atenúa cuando nada la reproduce.
            add {
                CaratulasTransitionRow(enabled = transitionsPlay)
            }
            add {
                CaratulasSyncNote(
                    master = master,
                    crossfadeOn = crossfadeOn,
                    keepWithout = keepWithout,
                    crossfadeSeconds = crossfadeSeconds,
                    animationSeconds = animationSeconds,
                )
            }
        },
    )
}

/** The live sync note: off with the master off; otherwise the animation's own time — 2/3 of the crossfade's, or the 2 s default. */
@Composable
private fun CaratulasSyncNote(
    master: Boolean,
    crossfadeOn: Boolean,
    keepWithout: Boolean,
    crossfadeSeconds: Int,
    animationSeconds: Int,
) {
    val text = when {
        !master -> stringResource(R.string.settings_caratulas_sync_master_off)
        crossfadeOn -> stringResource(
            R.string.settings_caratulas_sync_active,
            animationSeconds,
            crossfadeSeconds,
        )
        keepWithout -> stringResource(
            R.string.settings_caratulas_sync_no_crossfade,
            (CaratulasTransitions.NO_CROSSFADE_MS / 1000L).toInt(),
        )
        else -> stringResource(R.string.settings_caratulas_sync_paused)
    }
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = SettingsRowPadH, vertical = SettingsRowPadV),
    )
}
