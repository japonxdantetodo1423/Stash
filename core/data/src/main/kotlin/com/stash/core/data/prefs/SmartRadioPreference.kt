package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.stash.core.data.radio.intelligence.RadioDiscoveryLevel
import com.stash.core.data.radio.intelligence.RadioLearningMode
import com.stash.core.data.radio.intelligence.RadioProfilePolicy
import com.stash.core.data.radio.intelligence.RadioQueueSizeMode
import com.stash.core.data.radio.intelligence.SmartRadioConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** Dedicated DataStore for the Smart Radio's choices (profiles, learning, queue size, discovery). */
internal val Context.smartRadioDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "smart_radio_preference",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * The Smart Radio's saved choices — the app-wide defaults every station starts from (the
 * per-radio snapshot is taken when a station starts, so a station keeps its own choice for its
 * whole life, exactly as the design's "a default in Stash, a choice per radio" asks).
 *
 * The three learning profiles are stored as the five independent [RadioProfilePolicy] switches
 * (design section 2D: combinable, never an exclusive pick); [RadioLearningMode] rides beside them
 * as the compatibility summary, so every stored row keeps reading true.
 *
 * The section's three switches (2026-12-31) ride ON TOP of the stored choice, never rewriting
 * what is stored underneath them: the master ("Radio inteligente") is the feature itself, the
 * personalization switch says whether what was learned may shape a station's queue, and the
 * collection switch says whether listening events are recorded into the learned profiles — the
 * two intelligence controls the design keeps independent (learning can run while the influence
 * is off, and the influence can draw on profiles while the collection is off).
 *
 * An unknown stored key or an unreadable store reads as [DEFAULT], never as a failure: this sits
 * in front of every station, and a broken store must not wedge playback.
 */
interface SmartRadioPreference {
    /** The whole configuration as it changes. */
    val config: Flow<SmartRadioConfig>

    /** The configuration a station starting right now would take. */
    suspend fun current(): SmartRadioConfig

    suspend fun setLearningMode(mode: RadioLearningMode)

    /** Stores the five profile switches; the compatibility mode follows them. */
    suspend fun setPolicy(policy: RadioProfilePolicy)

    suspend fun setQueueSize(size: RadioQueueSizeMode)
    suspend fun setDiscovery(level: RadioDiscoveryLevel)

    /** The section's master: the Smart Radio on, or the stations exactly as they always were. */
    val enabled: Flow<Boolean>
    suspend fun setEnabled(enabled: Boolean)

    /** Whether what was learned may shape a station's queue (the influence). */
    val personalization: Flow<Boolean>
    suspend fun setPersonalization(on: Boolean)

    /** Whether listening events are recorded into the learned profiles (the collection). */
    val collection: Flow<Boolean>
    suspend fun setCollection(on: Boolean)

    companion object {
        /** Independent learning, an unlimited queue, a balanced discovery mix — the design's defaults. */
        val DEFAULT = SmartRadioConfig()

        /** Always [DEFAULT] and all three switches on, for hand-built ViewModels and players. */
        val Default: SmartRadioPreference = object : SmartRadioPreference {
            override val config: kotlinx.coroutines.flow.Flow<SmartRadioConfig> =
                kotlinx.coroutines.flow.flowOf(DEFAULT)
            override suspend fun current(): SmartRadioConfig = DEFAULT
            override suspend fun setLearningMode(mode: RadioLearningMode) = Unit
            override suspend fun setPolicy(policy: RadioProfilePolicy) = Unit
            override suspend fun setQueueSize(size: RadioQueueSizeMode) = Unit
            override suspend fun setDiscovery(level: RadioDiscoveryLevel) = Unit
            override val enabled: kotlinx.coroutines.flow.Flow<Boolean> = kotlinx.coroutines.flow.flowOf(true)
            override suspend fun setEnabled(enabled: Boolean) = Unit
            override val personalization: kotlinx.coroutines.flow.Flow<Boolean> = kotlinx.coroutines.flow.flowOf(true)
            override suspend fun setPersonalization(on: Boolean) = Unit
            override val collection: kotlinx.coroutines.flow.Flow<Boolean> = kotlinx.coroutines.flow.flowOf(true)
            override suspend fun setCollection(on: Boolean) = Unit
        }
    }
}

@Singleton
class SmartRadioPreferencesManager @Inject constructor(
    @ApplicationContext private val context: Context,
) : SmartRadioPreference {

    private val learningKey = stringPreferencesKey("smart_radio_learning")
    private val policyKey = stringPreferencesKey("smart_radio_policy")
    private val queueSizeKey = stringPreferencesKey("smart_radio_queue_size")
    private val discoveryKey = stringPreferencesKey("smart_radio_discovery")
    private val enabledKey = booleanPreferencesKey("smart_radio_enabled")
    private val personalizationKey = booleanPreferencesKey("smart_radio_personalization")
    private val collectionKey = booleanPreferencesKey("smart_radio_collection")

    override val config: Flow<SmartRadioConfig> = context.smartRadioDataStore.data
        .map { prefs ->
            val mode = RadioLearningMode.fromKey(prefs[learningKey]) ?: SmartRadioPreference.DEFAULT.learningMode
            val policy = RadioProfilePolicy.parse(prefs[policyKey], mode)
            SmartRadioConfig(
                learningMode = policy.mode(),
                policy = policy,
                queueSize = RadioQueueSizeMode.fromKey(prefs[queueSizeKey]) ?: SmartRadioPreference.DEFAULT.queueSize,
                discovery = RadioDiscoveryLevel.fromKey(prefs[discoveryKey]) ?: SmartRadioPreference.DEFAULT.discovery,
            ).withIntelligenceSwitches(
                enabled = prefs[enabledKey] ?: true,
                personalization = prefs[personalizationKey] ?: true,
                collection = prefs[collectionKey] ?: true,
            )
        }
        .distinctUntilChanged()
        .catch { emit(SmartRadioPreference.DEFAULT) }

    override val enabled: Flow<Boolean> = context.smartRadioDataStore.data
        .map { it[enabledKey] ?: true }
        .distinctUntilChanged()
        .catch { emit(true) }

    override val personalization: Flow<Boolean> = context.smartRadioDataStore.data
        .map { it[personalizationKey] ?: true }
        .distinctUntilChanged()
        .catch { emit(true) }

    override val collection: Flow<Boolean> = context.smartRadioDataStore.data
        .map { it[collectionKey] ?: true }
        .distinctUntilChanged()
        .catch { emit(true) }

    override suspend fun current(): SmartRadioConfig = config.first()

    override suspend fun setLearningMode(mode: RadioLearningMode) {
        context.smartRadioDataStore.edit {
            it[learningKey] = mode.key
            it[policyKey] = RadioProfilePolicy.of(mode).encode()
        }
    }

    override suspend fun setPolicy(policy: RadioProfilePolicy) {
        context.smartRadioDataStore.edit {
            it[policyKey] = policy.encode()
            it[learningKey] = policy.mode().key
        }
    }

    override suspend fun setQueueSize(size: RadioQueueSizeMode) {
        context.smartRadioDataStore.edit { it[queueSizeKey] = size.key }
    }

    override suspend fun setDiscovery(level: RadioDiscoveryLevel) {
        context.smartRadioDataStore.edit { it[discoveryKey] = level.key }
    }

    override suspend fun setEnabled(enabled: Boolean) {
        context.smartRadioDataStore.edit { it[enabledKey] = enabled }
    }

    override suspend fun setPersonalization(on: Boolean) {
        context.smartRadioDataStore.edit { it[personalizationKey] = on }
    }

    override suspend fun setCollection(on: Boolean) {
        context.smartRadioDataStore.edit { it[collectionKey] = on }
    }
}

/**
 * The three switches folded into the configuration a station actually takes. The stored rows are
 * never rewritten underneath the switches, so turning one back on restores exactly what was saved.
 *
 * - The master off: [SmartRadioConfig.Off]'s shape — the stations exactly as they always were.
 * - Personalization off: nothing is consulted (no influence on the queue) while a non-OFF mode is
 *   kept, so the session still records its events — the design's "learning runs without
 *   influencing"; the planner finds no profile to weigh and leaves the engine's order alone.
 * - Collection off: nothing is contributed — the profiles keep feeding stations from what they
 *   already hold, but no new lesson is written.
 */
private fun SmartRadioConfig.withIntelligenceSwitches(
    enabled: Boolean,
    personalization: Boolean,
    collection: Boolean,
): SmartRadioConfig {
    if (enabled && personalization && collection) return this
    if (!enabled) {
        return SmartRadioConfig(
            learningMode = RadioLearningMode.OFF,
            policy = RadioProfilePolicy(consultOwn = false),
            queueSize = queueSize,
            discovery = discovery,
        )
    }
    var policy = this.policy
    if (!personalization) {
        policy = RadioProfilePolicy(
            consultOwn = false,
            consultShared = false,
            consultGlobal = false,
            contributeShared = this.policy.contributeShared,
            contributeGlobal = this.policy.contributeGlobal,
        )
    }
    if (!collection) {
        policy = policy.copy(contributeShared = false, contributeGlobal = false)
    }
    val mode = if (!personalization) RadioLearningMode.INDEPENDENT else policy.mode()
    return SmartRadioConfig(
        learningMode = mode,
        policy = policy,
        queueSize = queueSize,
        discovery = discovery,
    )
}
