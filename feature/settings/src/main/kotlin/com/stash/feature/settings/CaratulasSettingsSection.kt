package com.stash.feature.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.feature.settings.components.SettingsGroupCard
import com.stash.feature.settings.components.SettingsKey
import com.stash.feature.settings.components.SettingsSectionLabel
import com.stash.feature.settings.components.SettingsToggleRow
import com.stash.feature.settings.components.settingsTarget

/**
 * Settings > Appearance > Album covers: the cover hand-over between songs.
 *
 * The master switch first — cover animations. Off, and every transition option below sits grayed
 * out and inert: the app does not animate its cover at all, and every surface swaps directly.
 * The widgets-and-system surfaces are not animated AT ALL: the widget, the floating island, the
 * control centre and KLWP take each new cover directly and reliably, so their old switch left
 * the section with the feature.
 *
 * Under the master: the in-app switch, and the transition picker's row. The keep-transitions-
 * without-crossfade option is GONE (rama «Transiciones de carátulas 2», the total decoupling):
 * the hand-over no longer depends on the crossfade's time, state, duration or activation in any
 * way, so there is no timing source left for such an option to keep alive. It fired strictly on
 * a track change — manual or automatic — the same playing or paused, at its own fixed
 * intermediate duration, so no row or text here mentions the blend any more.
 *
 * The Undo row stays out of this list: the Deshacer lives in the cover transition sheet's top
 * bar, watching that session's transition picks only.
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

    // The hand-over runs while the master and the in-app switch both say so: nothing of the
    // crossfade gates it — no timing source, no pause when a blend is off. A track change
    // alone fires the transition, playing or paused.
    val transitionsPlay = master && inApp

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
