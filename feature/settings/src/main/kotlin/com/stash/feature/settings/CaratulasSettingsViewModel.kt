package com.stash.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.CaratulasTransitionPreference
import com.stash.core.data.prefs.CrossfadePreference
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The Carátulas section's own ViewModel (the screen's other sections each carry one too),
 * so the monolithic [SettingsViewModel] stays untouched: the two master switches, the guard
 * for the at-least-one-on rule, the keep-transitions-without-crossfade option, and the
 * crossfade state the transitions follow.
 *
 * The guard lives here as well as in the preference store: the store refuses the write, and
 * the row shows why the switch bounced back instead of silently doing nothing. The
 * keep-without-crossfade option has no guard — it is free to flip, and the screen grays it
 * out while crossfade is on (it would have nothing to keep: the crossfade already runs the
 * hand-over), so the two settings can never contradict each other.
 */
@HiltViewModel
class CaratulasSettingsViewModel @Inject constructor(
    private val caratulas: CaratulasTransitionPreference,
    crossfade: CrossfadePreference,
) : ViewModel() {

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

    /** True for a few seconds after the last lit switch was asked to go off. */
    val guardNotice = MutableStateFlow(false)

    /** Persists the in-app switch flip, refusing the one that would leave both off. */
    fun onInAppToggle(enabled: Boolean) {
        if (!enabled && !widgetsSystem.value) {
            showGuard()
            return
        }
        viewModelScope.launch { caratulas.setEnabledInApp(enabled) }
    }

    /** Persists the widgets-and-system switch flip under the same rule. */
    fun onWidgetsSystemToggle(enabled: Boolean) {
        if (!enabled && !inApp.value) {
            showGuard()
            return
        }
        viewModelScope.launch { caratulas.setEnabledWidgetsSystem(enabled) }
    }

    /** Persists the keep-transitions-without-crossfade flip. No guard: it never leaves the feature dead. */
    fun onKeepWithoutToggle(enabled: Boolean) {
        viewModelScope.launch { caratulas.setKeepWithoutCrossfade(enabled) }
    }

    private fun showGuard() {
        guardNotice.value = true
        viewModelScope.launch {
            delay(4_000)
            guardNotice.value = false
        }
    }
}
