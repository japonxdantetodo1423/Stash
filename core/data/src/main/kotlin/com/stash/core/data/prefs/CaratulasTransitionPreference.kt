package com.stash.core.data.prefs

import kotlinx.coroutines.flow.Flow

/**
 * The carátulas (album-cover) transition preferences: where cover transitions play (inside
 * the app, and on the widgets and system surfaces) and which transition is selected. One
 * global transition for every surface — there is no per-surface choice.
 *
 * Both switches default to ON, and at least one of them must stay on: turning the last lit
 * one off is refused (the write keeps the current value and the settings row explains why).
 * The transition's duration is not stored here — it is always the crossfade's own duration,
 * read live through [CaratulasTransitionSync]; with crossfade off the transitions pause on
 * their own, without touching these switches, and resume when it comes back on.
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

    /** The selected transition's id, defaulting to [CaratulasTransitions.DEFAULT_ID] ("fundido"). */
    val selectedTransitionId: Flow<String>

    /** Persists the in-app switch. A write refused by the at-least-one-on rule keeps the old value. */
    suspend fun setEnabledInApp(value: Boolean)

    /** Persists the widgets-and-system switch under the same rule. */
    suspend fun setEnabledWidgetsSystem(value: Boolean)

    /** Persists the selected transition id (one of the `:core:ui` catalog's ids). */
    suspend fun setSelectedTransitionId(id: String)
}

/** The ids the preference stores. The catalog itself lives in `:core:ui` (CaratulasTransition). */
object CaratulasTransitions {

    /** The default and initial transition: a plain crossfade between the two covers. */
    const val DEFAULT_ID = "fundido"
}

/**
 * The at-least-one-on rule, on its own so it can be tested without a DataStore: a switch may
 * turn off only while the other one stays on.
 */
fun caratulasSwitchAllowed(newValue: Boolean, otherOn: Boolean): Boolean = newValue || otherOn

/** One snapshot of the carátulas transition system, combined from the switches and the crossfade. */
data class CaratulasTransitionState(
    val inAppActive: Boolean,
    val widgetsSystemActive: Boolean,
    val durationMs: Long,
    val selectedId: String,
)
