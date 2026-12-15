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
 * refused and the section says why. The keep-transitions-without-crossfade toggle (no filler
 * text under it) lets the hand-over keep running at its 2 s default while crossfade is off;
 * while crossfade is on it grays out, because there is nothing left for it to keep — the
 * dependencies can never contradict each other. The transition's duration is not a knob here:
 * with crossfade on the animation runs at two thirds of the crossfade's own time, and the
 * note under the rows says so, live. With crossfade off and the keep option off as well, the
 * transition-dependent controls gray out — the picker stops answering — and the note explains
 * the pause.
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
    val keepWithout by viewModel.keepWithout.collectAsStateWithLifecycle()
    val crossfadeMs by viewModel.durationMs.collectAsStateWithLifecycle()
    val guardNotice by viewModel.guardNotice.collectAsStateWithLifecycle()

    // The hand-over runs while the crossfade does, or while the keep option carries it at its
    // 2 s default; otherwise every transition-dependent control is dead weight and grays out.
    val transitionsPlay = crossfadeOn || keepWithout
    val crossfadeSeconds = ((crossfadeMs + 500L) / 1000L).toInt().coerceIn(1, 12)
    val animationMs = caratulasAnimationMs(crossfadeOn, crossfadeMs)
    val animationSeconds = ((animationMs + 500L) / 1000L).toInt().coerceIn(1, 8)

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
            // La opción exclusiva del modo sin crossfade (rama `configuracion`): sin texto de
            // relleno debajo — el título y el interruptor, nada más. Con el crossfade activo se
            // atenúa: no hay nada que mantener, la animación ya corre a 2/3 del crossfade.
            add {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_caratulas_keep_title),
                    checked = keepWithout,
                    enabled = !crossfadeOn,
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
                    crossfadeOn = crossfadeOn,
                    keepWithout = keepWithout,
                    crossfadeSeconds = crossfadeSeconds,
                    animationSeconds = animationSeconds,
                )
            }
            if (guardNotice) {
                add { CaratulasGuardNotice() }
            }
        },
    )
}

/** The live sync note: the animation's own time — 2/3 of the crossfade's, or the 2 s default. */
@Composable
private fun CaratulasSyncNote(
    crossfadeOn: Boolean,
    keepWithout: Boolean,
    crossfadeSeconds: Int,
    animationSeconds: Int,
) {
    val text = when {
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
