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
import com.stash.feature.settings.components.SettingsGroupCard
import com.stash.feature.settings.components.SettingsKey
import com.stash.feature.settings.components.SettingsRowPadH
import com.stash.feature.settings.components.SettingsRowPadV
import com.stash.feature.settings.components.SettingsSectionLabel
import com.stash.feature.settings.components.SettingsToggleRow
import com.stash.feature.settings.components.settingsTarget

/**
 * Settings > Appearance > Album covers: the cover hand-over between songs.
 *
 * Two master switches — where the transitions play (inside the app, or on the widgets and
 * system surfaces) — with at least one of them always on: turning off the last lit one is
 * refused and the section says why. The transition's duration is not a knob here: it is
 * always the crossfade's own, and the note under the switches says so, live. With crossfade
 * off the transitions pause on their own; nothing else on this section changes.
 *
 * La fila del selector (rama `transiciones`) vive en esta misma tarjeta: la única transición
 * global que reproduce cada superficie, elegida del catálogo de veinte entradas agrupado por
 * sus cuatro familias y probada en vivo en su hoja inferior.
 */
@Composable
internal fun CaratulasSettingsSection(viewModel: CaratulasSettingsViewModel = hiltViewModel()) {
    val inApp by viewModel.inApp.collectAsStateWithLifecycle()
    val widgetsSystem by viewModel.widgetsSystem.collectAsStateWithLifecycle()
    val crossfadeOn by viewModel.crossfadeEnabled.collectAsStateWithLifecycle()
    val durationMs by viewModel.durationMs.collectAsStateWithLifecycle()
    val guardNotice by viewModel.guardNotice.collectAsStateWithLifecycle()

    SettingsSectionLabel(stringResource(R.string.settings_caratulas_section))
    SettingsGroupCard(
        rows = buildList {
            add {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_caratulas_in_app_title),
                    modifier = Modifier.settingsTarget(SettingsKey.CARATULAS),
                    subtitle = stringResource(R.string.settings_caratulas_in_app_desc),
                    checked = inApp,
                    onCheckedChange = viewModel::onInAppToggle,
                )
            }
            add {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_caratulas_widgets_title),
                    subtitle = stringResource(R.string.settings_caratulas_widgets_desc),
                    checked = widgetsSystem,
                    onCheckedChange = viewModel::onWidgetsSystemToggle,
                )
            }
            // La transición en sí (rama `transiciones`): una transición global para cada
            // superficie, elegida del catálogo agrupado por sus cuatro familias y probada
            // en vivo en la hoja. Su duración es la propia del crossfade — la nota de abajo.
            add {
                CaratulasTransitionRow()
            }
            add {
                CaratulasSyncNote(
                    crossfadeOn = crossfadeOn,
                    seconds = (durationMs / 1000L).toInt().coerceIn(1, 12),
                )
            }
            if (guardNotice) {
                add { CaratulasGuardNotice() }
            }
        },
    )
}

/** The live sync note: the duration is the crossfade's, and with it off everything pauses. */
@Composable
private fun CaratulasSyncNote(crossfadeOn: Boolean, seconds: Int) {
    val text = if (crossfadeOn) {
        stringResource(R.string.settings_caratulas_sync_active, seconds)
    } else {
        stringResource(R.string.settings_caratulas_sync_paused)
    }
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = SettingsRowPadH, vertical = SettingsRowPadV),
    )
}

/** Why the last lit switch bounced back on. */
@Composable
private fun CaratulasGuardNotice() {
    Text(
        text = stringResource(R.string.settings_caratulas_guard_notice),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.padding(horizontal = SettingsRowPadH, vertical = SettingsRowPadV),
    )
}
