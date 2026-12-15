package com.stash.core.data.prefs

import kotlinx.coroutines.flow.Flow

/**
 * The carátulas (album-cover) transition preferences: where cover transitions play (inside
 * the app, and on the widgets and system surfaces), which transition is selected, and whether
 * the hand-over keeps running (at [CaratulasTransitions.NO_CROSSFADE_MS]) when crossfade is off.
 * One global transition for every surface — there is no per-surface choice.
 *
 * Both switches default to ON, and at least one of them must stay on: turning the last lit
 * one off is refused (the write keeps the current value and the settings row explains why).
 * The transition's duration is not stored here: with crossfade on it scales to two thirds of
 * the crossfade's own duration, read live through [CaratulasTransitionSync]; with crossfade
 * off it stays at the fixed 2 s default while [keepWithoutCrossfade] is on, and the
 * transitions pause on their own when it is off — without touching these switches.
 *
 * Lives in `:core:data` so feature modules can inject it without depending on a concrete
 * preferences implementation. The DataStore-backed implementation is
 * [CaratulasTransitionPreferencesManager], bound via Hilt in `RepositoryModule`.
 */
interface CaratulasTransitionPreference {

    /** Cover transitions inside the app (mini player, Now Playing). Default true. */
    val enabledInApp: Flow<Boolean>

    /** The cover hand-over on the home-screen widget and the system surfaces. Default true. */
    val enabledWidgetsSystem: Flow<Boolean>

    /**
     * Keeps the cover transitions running — at the fixed [CaratulasTransitions.NO_CROSSFADE_MS]
     * default — even while crossfade is off. Default false. Free to flip: with crossfade on it
     * has no effect (the crossfade's own timing already runs the hand-over), so the settings
     * row grays it out instead of refusing the state.
     */
    val keepWithoutCrossfade: Flow<Boolean>

    /** The selected transition's id, defaulting to [CaratulasTransitions.DEFAULT_ID] ("fundido"). */
    val selectedTransitionId: Flow<String>

    /** Persists the in-app switch. A write refused by the at-least-one-on rule keeps the old value. */
    suspend fun setEnabledInApp(value: Boolean)

    /** Persists the widgets-and-system switch under the same rule. */
    suspend fun setEnabledWidgetsSystem(value: Boolean)

    /** Persists whether the transitions keep running (at 2 s) while crossfade is off. */
    suspend fun setKeepWithoutCrossfade(value: Boolean)

    /** Persists the selected transition id (one of the `:core:ui` catalog's ids). */
    suspend fun setSelectedTransitionId(id: String)
}

/** The ids the preference stores. The catalog itself lives in `:core:ui` (CaratulasTransition). */
object CaratulasTransitions {

    /** The default and initial transition: a plain crossfade between the two covers. */
    const val DEFAULT_ID = "fundido"

    /**
     * The animation's duration when there is no crossfade to follow: the fixed 2 s default the
     * keep-transitions-without-crossfade option runs at. Not adjustable — the option is on/off.
     */
    const val NO_CROSSFADE_MS = 2_000L
}

/**
 * The at-least-one-on rule, on its own so it can be tested without a DataStore: a switch may
 * turn off only while the other one stays on.
 */
fun caratulasSwitchAllowed(newValue: Boolean, otherOn: Boolean): Boolean = newValue || otherOn

/**
 * The cover animation's duration, resolved from the crossfade's own: while the crossfade is on
 * the animation scales to two thirds of it (clamped first, so a harsh setting never inflates
 * the eye's hand-over), and without crossfade it is the fixed 2 s default the
 * keep-transitions-without-crossfade option runs at. Pure function, tested without a DataStore.
 */
fun caratulasAnimationMs(crossfadeOn: Boolean, crossfadeMs: Long): Long =
    if (crossfadeOn) clampCrossfadeMs(crossfadeMs) / 3L * 2L else CaratulasTransitions.NO_CROSSFADE_MS

/** One snapshot of the carátulas transition system, combined from the switches and the crossfade. */
data class CaratulasTransitionState(
    val inAppActive: Boolean,
    val widgetsSystemActive: Boolean,

    /**
     * The animation's own duration, already resolved: two thirds of the crossfade's while it is
     * on, the fixed 2 s default while the keep-without-crossfade option carries it. Every
     * surface (in-app renderer, widget hold, MediaSession art hold) reads this one value.
     */
    val durationMs: Long,
    val selectedId: String,
)
