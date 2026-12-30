package com.stash.feature.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.data.prefs.caratulasMasterActive
import com.stash.feature.settings.components.SettingsGroupCard
import com.stash.feature.settings.components.SettingsKey
import com.stash.feature.settings.components.SettingsSectionLabel
import com.stash.feature.settings.components.SettingsToggleRow
import com.stash.feature.settings.components.settingsTarget

/**
 * Settings > Appearance > Album covers: the cover hand-over between songs.
 *
 * The master switch first — cover animations, fully independent of the audio crossfade. Off,
 * and every transition option below sits grayed out and inert: the app does not animate its
 * cover even while the crossfade stays on; the listener can silence the animations without
 * touching the blend the ear hears. The widgets-and-system surfaces are no longer animated
 * AT ALL (punto 5): the widget, the floating island, the control centre and KLWP take each
 * new cover directly and reliably, so their old switch left the section with the feature.
 *
 * Under the master: the in-app switch, and the keep-transitions-without-crossfade toggle. The
 * transition's duration is not a knob here either, and no note spells it out any more (punto 2):
 * the timing text under the rows — the formula and its recalculated seconds — left with the
 * runtime it described, because the sync resolves the hand-over's window itself and CENTRES it
 * on the crossfade's own blend (punto 1), not at the two-thirds note's say-so. With the master
 * on but crossfade off and the keep option off as well, the transition-dependent controls gray
 * out — the picker stops answering — on their own.
 *
 * The Undo row is gone from this list too (punto 3): the Deshacer lives in the cover transition
 * sheet's top bar now, watching that session's transition picks only.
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

    // The hand-over runs while the master says so AND there is a timing source — the
    // crossfade's own blend, or the keep option at its 2 s default; otherwise every
    // transition-dependent control is dead weight and grays out.
    val transitionsPlay = caratulasMasterActive(master, crossfadeOn, keepWithout)

    SettingsSectionLabel(stringResource(R.string.settings_caratulas_section))
    SettingsGroupCard(
        rows = buildList {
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
            // La opción exclusiva del modo sin crossfade (rama `configuracion`): el título y
            // el interruptor, nada más. Con el crossfade activo se atenúa: no hay nada que
            // mantener, la animación ya corre centrada en la ventana del crossfade.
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
            // en vivo en la hoja. Se atenúa cuando nada la reproduce. Su Deshacer de sesión
            // vive en la barra superior de esa hoja (punto 3), no aquí.
            add {
                CaratulasTransitionRow(enabled = transitionsPlay)
            }
        },
    )
}
