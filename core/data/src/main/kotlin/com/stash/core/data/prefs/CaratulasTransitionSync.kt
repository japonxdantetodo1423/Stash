package com.stash.core.data.prefs

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import javax.inject.Inject
import javax.inject.Singleton

/** The switches and the crossfade's timing, combined once; the state pairs them with the transition. */
private data class CaratulasTiming(
    val master: Boolean,
    val inApp: Boolean,
    val widgetsSystem: Boolean,
    val keepWithout: Boolean,
    val crossfadeOn: Boolean,
    val crossfadeMs: Long,
)

/** The where-switches and the crossfade's timing, bundled so the master rides on top of them. */
private data class CaratulasWhere(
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
 *  - the master switch decides WHETHER any cover animation runs at all, fully independent of
 *    the audio crossfade: off, every surface (inside the app, on the widgets, on the system
 *    elements) swaps its cover without a transition — even while the crossfade stays on. The
 *    listener can silence the animations without touching the blend the ear hears;
 *  - with the master on and crossfade on, the animation's duration scales to TWO THIRDS of the
 *    crossfade's own ([caratulasAnimationMs], crossfade clamped to 1000..12000 ms first), so
 *    changing the crossfade re-times every cover hand-over at once while the eye's hand-over
 *    stays lighter than the ear's blend;
 *  - with crossfade off, the keep-transitions-without-crossfade option carries the hand-over
 *    at the fixed 2 s default ([CaratulasTransitions.NO_CROSSFADE_MS]) — and when that option
 *    is off too, the surfaces report inactive: the transitions pause on their own, without
 *    touching the switches, and resume when crossfade (or the option) comes back on;
 *  - the where-switches decide WHERE it plays (inside the app, and on widgets and system),
 *    freely — both may sit off: nothing is mandatory.
 *
 * Everything is computed on the device from the preference flows: nothing leaves the phone.
 */
@Singleton
class CaratulasTransitionSync @Inject constructor(
    private val caratulas: CaratulasTransitionPreference,
    private val crossfade: CrossfadePreference,
) {
    // combine() only has typed overloads up to FIVE flows: the master rides on top of the bundle
    // the where-switches and the crossfade already form, instead of the vararg array version.
    private val where: Flow<CaratulasWhere> = combine(
        caratulas.enabledInApp,
        caratulas.enabledWidgetsSystem,
        caratulas.keepWithoutCrossfade,
        crossfade.enabled,
        crossfade.durationMs,
    ) { inApp, widgetsSystem, keepWithout, crossfadeOn, crossfadeMs ->
        CaratulasWhere(inApp, widgetsSystem, keepWithout, crossfadeOn, crossfadeMs)
    }

    private val timing: Flow<CaratulasTiming> = combine(
        caratulas.masterEnabled,
        where,
    ) { master, w ->
        CaratulasTiming(master, w.inApp, w.widgetsSystem, w.keepWithout, w.crossfadeOn, w.crossfadeMs)
    }

    /** Emits the combined state; the first emission lands as soon as the flows do. */
    val state: Flow<CaratulasTransitionState> = combine(
        timing,
        caratulas.selectedTransitionId,
    ) { timing, selectedId ->
        // The hand-over runs while the master says so AND there is a timing source: the
        // crossfade's own blend, or the keep-without-crossfade option at its 2 s default.
        // The master off — crossfade on or not — and the surfaces all pause on their own.
        val surfacesAnimate = caratulasMasterActive(timing.master, timing.crossfadeOn, timing.keepWithout)
        CaratulasTransitionState(
            inAppActive = timing.inApp && surfacesAnimate,
            widgetsSystemActive = timing.widgetsSystem && surfacesAnimate,
            durationMs = caratulasAnimationMs(timing.crossfadeOn, timing.crossfadeMs),
            selectedId = selectedId,
        )
    }
}
