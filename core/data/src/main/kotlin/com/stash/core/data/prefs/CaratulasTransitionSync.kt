package com.stash.core.data.prefs

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Binds the carátulas transitions to the audio crossfade — the single source of truth every
 * surface reads:
 *
 *  - the duration is always the crossfade's own ([CrossfadePreference.durationMs], clamped to
 *    1000..12000 ms), so changing the crossfade re-times every cover hand-over at once;
 *  - with crossfade off both surfaces report inactive: the transitions pause on their own,
 *    without touching the switches, and resume when crossfade comes back on;
 *  - the switches decide WHERE it plays (inside the app, and on widgets and system), with at
 *    least one of them on ([caratulasSwitchAllowed]).
 *
 * Everything is computed on the device from two preference flows: nothing leaves the phone.
 */
@Singleton
class CaratulasTransitionSync @Inject constructor(
    private val caratulas: CaratulasTransitionPreference,
    private val crossfade: CrossfadePreference,
) {
    /** Emits the combined state; the first emission lands as soon as the flows do. */
    val state: Flow<CaratulasTransitionState> = combine(
        caratulas.enabledInApp,
        caratulas.enabledWidgetsSystem,
        crossfade.enabled,
        crossfade.durationMs,
        caratulas.selectedTransitionId,
    ) { inApp, widgetsSystem, crossfadeOn, durationMs, selectedId ->
        CaratulasTransitionState(
            inAppActive = inApp && crossfadeOn,
            widgetsSystemActive = widgetsSystem && crossfadeOn,
            durationMs = clampCrossfadeMs(durationMs),
            selectedId = selectedId,
        )
    }
}
