package com.stash.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.CaratulasTransitionPreference
import com.stash.core.data.prefs.CrossfadePreference
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The Carátulas section's own ViewModel (the screen's other sections each carry one too), so
 * the monolithic [SettingsViewModel] stays untouched: the master switch, the two where-switches,
 * the keep-transitions-without-crossfade option, and the crossfade state the transitions follow.
 *
 * Nothing is refused here: animations are never mandatory, so every switch is free to flip. The
 * master off turns them ALL off — inside the app, on widgets and on the system surfaces — even
 * while the crossfade stays on, and the section grays out everything that depends on it instead
 * of bouncing a switch back. The keep-without-crossfade option grays out while crossfade is on
 * (it would have nothing to keep: the crossfade already runs the hand-over), so the settings can
 * never contradict each other.
 */
@HiltViewModel
class CaratulasSettingsViewModel @Inject constructor(
    private val caratulas: CaratulasTransitionPreference,
    crossfade: CrossfadePreference,
) : ViewModel() {

    /**
     * The master switch — cover animations everywhere, fully independent of the audio crossfade.
     * On by default. Off, no surface animates its cover, whatever the crossfade does.
     */
    val master: StateFlow<Boolean> = caratulas.masterEnabled.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        true,
    )

    /** The in-app cover transitions switch (mini player, Now Playing). On by default. */
    val inApp: StateFlow<Boolean> = caratulas.enabledInApp.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        true,
    )

    /** The widgets-and-system cover hand-over switch. On by default. */
    val widgetsSystem: StateFlow<Boolean> = caratulas.enabledWidgetsSystem.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        true,
    )

    /** Whether crossfade is on: with it off, both switches report paused. */
    val crossfadeEnabled: StateFlow<Boolean> = crossfade.enabled.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        false,
    )

    /** The keep-transitions-without-crossfade option. Off by default, free to flip. */
    val keepWithout: StateFlow<Boolean> = caratulas.keepWithoutCrossfade.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        false,
    )

    /** The crossfade's own duration (clamped 1000–12000 ms); the animation scales to 2/3 of it. */
    val durationMs: StateFlow<Long> = crossfade.durationMs.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        6_000L,
    )

    /** Persists the master flip — always: off is a real state, not a refused one. */
    fun onMasterToggle(enabled: Boolean) {
        viewModelScope.launch { caratulas.setMasterEnabled(enabled) }
    }

    /** Persists the in-app switch flip — freely. */
    fun onInAppToggle(enabled: Boolean) {
        viewModelScope.launch { caratulas.setEnabledInApp(enabled) }
    }

    /** Persists the widgets-and-system switch flip — freely. */
    fun onWidgetsSystemToggle(enabled: Boolean) {
        viewModelScope.launch { caratulas.setEnabledWidgetsSystem(enabled) }
    }

    /** Persists the keep-without-crossfade flip. No guard: it never leaves the feature dead. */
    fun onKeepWithoutToggle(enabled: Boolean) {
        viewModelScope.launch { caratulas.setKeepWithoutCrossfade(enabled) }
    }
}
