package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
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

    companion object {
        /** Independent learning, an unlimited queue, a balanced discovery mix — the design's defaults. */
        val DEFAULT = SmartRadioConfig()

        /** Always [DEFAULT], for hand-built ViewModels and players that leave the Smart Radio alone. */
        val Default: SmartRadioPreference = object : SmartRadioPreference {
            override val config: kotlinx.coroutines.flow.Flow<SmartRadioConfig> =
                kotlinx.coroutines.flow.flowOf(DEFAULT)
            override suspend fun current(): SmartRadioConfig = DEFAULT
            override suspend fun setLearningMode(mode: RadioLearningMode) = Unit
            override suspend fun setPolicy(policy: RadioProfilePolicy) = Unit
            override suspend fun setQueueSize(size: RadioQueueSizeMode) = Unit
            override suspend fun setDiscovery(level: RadioDiscoveryLevel) = Unit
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

    override val config: Flow<SmartRadioConfig> = context.smartRadioDataStore.data
        .map { prefs ->
            val mode = RadioLearningMode.fromKey(prefs[learningKey]) ?: SmartRadioPreference.DEFAULT.learningMode
            val policy = RadioProfilePolicy.parse(prefs[policyKey], mode)
            SmartRadioConfig(
                learningMode = policy.mode(),
                policy = policy,
                queueSize = RadioQueueSizeMode.fromKey(prefs[queueSizeKey]) ?: SmartRadioPreference.DEFAULT.queueSize,
                discovery = RadioDiscoveryLevel.fromKey(prefs[discoveryKey]) ?: SmartRadioPreference.DEFAULT.discovery,
            )
        }
        .distinctUntilChanged()
        .catch { emit(SmartRadioPreference.DEFAULT) }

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
}
