package com.stash.core.data.prefs

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import javax.inject.Inject
import javax.inject.Singleton

/** The switches and the crossfade's timing, combined once; the state pairs them with the transition. */
private data class CaratulasTiming(
    val inApp: Boolean,
    val widgetsSystem: Boolean,
    val keepWithout: Boolean,
    val crossfadeOn: Boolean,
    val crossfadeMs: Long,
)

/**
 * Binds the carátulas transitions to the audio crossfade — the single source of truth every
 * surface reads:
 *
 *  - the animation's duration scales to TWO THIRDS of the crossfade's own
 *    ([caratulasAnimationMs], crossfade clamped to 1000..12000 ms first), so changing the
 *    crossfade re-times every cover hand-over at once while the eye's hand-over stays lighter
 *    than the ear's blend;
 *  - with crossfade off, the keep-transitions-without-crossfade option carries the hand-over
 *    at the fixed 2 s default ([CaratulasTransitions.NO_CROSSFADE_MS]) — and when that option
 *    is off too, both surfaces report inactive: the transitions pause on their own, without
 *    touching the switches, and resume when crossfade (or the option) comes back on;
 *  - the switches decide WHERE it plays (inside the app, and on widgets and system), with at
 *    least one of them on ([caratulasSwitchAllowed]).
 *
 * Everything is computed on the device from three preference flows: nothing leaves the phone.
 */
@Singleton
class CaratulasTransitionSync @Inject constructor(
    private val caratulas: CaratulasTransitionPreference,
    private val crossfade: CrossfadePreference,
) {
    private val timing: Flow<CaratulasTiming> = combine(
        caratulas.enabledInApp,
        caratulas.enabledWidgetsSystem,
        caratulas.keepWithoutCrossfade,
        crossfade.enabled,
        crossfade.durationMs,
    ) { inApp, widgetsSystem, keepWithout, crossfadeOn, crossfadeMs ->
        CaratulasTiming(inApp, widgetsSystem, keepWithout, crossfadeOn, crossfadeMs)
    }

    /** Emits the combined state; the first emission lands as soon as the flows do. */
    val state: Flow<CaratulasTransitionState> = combine(
        timing,
        caratulas.selectedTransitionId,
    ) { timing, selectedId ->
        // The hand-over runs while the crossfade does, or while the keep-without-crossfade
        // option carries it at the 2 s default. Both off: the surfaces pause on their own.
        val surfacesAnimate = timing.crossfadeOn || timing.keepWithout
        CaratulasTransitionState(
            inAppActive = timing.inApp && surfacesAnimate,
            widgetsSystemActive = timing.widgetsSystem && surfacesAnimate,
            durationMs = caratulasAnimationMs(timing.crossfadeOn, timing.crossfadeMs),
            selectedId = selectedId,
        )
    }
}
