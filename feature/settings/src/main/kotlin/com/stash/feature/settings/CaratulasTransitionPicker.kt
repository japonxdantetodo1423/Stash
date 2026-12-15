package com.stash.feature.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.CaratulasTransitionPreference
import com.stash.core.ui.caratulas.CaratulasFamily
import com.stash.core.ui.caratulas.CaratulasTransition
import com.stash.core.ui.components.sheetBarsFollow
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.settings.components.SettingsValueRow
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The cover transition's picker ViewModel, kept beside the screen's other small ones
 * ([LyricsSettingsViewModel] and friends) so the monolithic [SettingsViewModel] stays untouched:
 * it reads and writes the global transition through the shared `CaratulasTransitionPreference`.
 */
@HiltViewModel
class CaratulasTransitionPickerViewModel @Inject constructor(
    private val caratulas: CaratulasTransitionPreference,
) : ViewModel() {

    /** The global transition, resolved from the stored id (unknown ids fall back to Fundido). */
    val selected: StateFlow<CaratulasTransition> = caratulas.selectedTransitionId
        .map { CaratulasTransition.fromId(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CaratulasTransition.DEFAULT)

    /** Persists the pick; the surfaces pick the change up through the sync's flow. */
    fun onSelect(transition: CaratulasTransition) {
        viewModelScope.launch { caratulas.setSelectedTransitionId(transition.id) }
    }
}

/**
 * The "Cover transition" row (rama `transiciones`): the one global transition every surface
 * plays, picked from the twenty-entry catalog grouped by its four families. Its duration is
 * never a setting here — it is always the crossfade's own, as the subtitle says. Fundido is
 * the initial default.
 */
@Composable
internal fun CaratulasTransitionRow(viewModel: CaratulasTransitionPickerViewModel = hiltViewModel()) {
    val selected by viewModel.selected.collectAsStateWithLifecycle()
    var sheetOpen by remember { mutableStateOf(false) }
    SettingsValueRow(
        title = stringResource(R.string.settings_caratulas_transition_title),
        subtitle = stringResource(R.string.settings_caratulas_transition_subtitle),
        value = stringResource(selected.labelRes),
        onClick = { sheetOpen = true },
    )
    if (sheetOpen) {
        CaratulasTransitionSheet(
            selected = selected,
            onSelect = { transition ->
                viewModel.onSelect(transition)
                sheetOpen = false
            },
            onDismiss = { sheetOpen = false },
        )
    }
}

/** The catalog sheet: twenty transitions under their four family headings, one marked current. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CaratulasTransitionSheet(
    selected: CaratulasTransition,
    onSelect: (CaratulasTransition) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = StashTheme.extendedColors.elevatedSurface,
        properties = sheetBarsFollow(StashTheme.extendedColors.elevatedSurface),
    ) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            Text(
                text = stringResource(R.string.settings_caratulas_transition_sheet_title),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
            CaratulasFamily.entries.forEach { family ->
                Text(
                    text = stringResource(family.labelRes),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp),
                )
                CaratulasTransition.entries.filter { it.family == family }.forEach { transition ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(transition) }
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(transition.labelRes),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (transition == selected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.weight(1f),
                        )
                        if (transition == selected) {
                            Text(
                                text = stringResource(R.string.settings_caratulas_transition_current),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }
}
