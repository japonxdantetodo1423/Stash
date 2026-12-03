package com.stash.data.download.files

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** Dedicated DataStore for Library Health's cover-cleanup run state. */
private val Context.coverCleanupDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "cover_cleanup_state",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * The cleanup run's state, on disk (#928): Library Health's "Delete stored
 * cover copies" works through a WorkManager worker now, so the progress the
 * screens show has to survive the process — Android can kill the app
 * mid-run, and the run resumes under WorkManager while the screens re-read
 * this store and pick the story up where it stands, not at Idle.
 *
 * The shape is [CoverCleanupState] exactly: [setRunning] carries the
 * unique-file progress as it goes, [setDone] the totals the run ended
 * with, [setIdle] clears the slate (a refused run, a failed attempt, a
 * cancelled one that WorkManager will re-run).
 *
 * An interface so the unit tests run the cleanup against a plain in-memory
 * fake — a DataStore wants a real Context, and the manager's tests construct
 * their subject with fakes, as the backfill worker's do with mocked
 * assisted params.
 */
interface CoverCleanupStateStore {
    /** The latest state, cold from disk — replayed to every new collector. */
    val state: Flow<CoverCleanupState>

    suspend fun setRunning(processed: Int, total: Int)

    suspend fun setDone(filesDeleted: Int, bytesFreed: Long, filesKept: Int)

    suspend fun setIdle()
}

/**
 * The on-disk store: one small DataStore file, rewritten as the run walks
 * its files (the same write-per-step cadence the backfill's row stamps use).
 * A store this build doesn't recognise — a future phase, a hand-edited file —
 * reads back as [CoverCleanupState.Idle] rather than crashing the reader.
 */
@Singleton
class DataStoreCoverCleanupStateStore @Inject constructor(
    @ApplicationContext private val context: Context,
) : CoverCleanupStateStore {

    private val phaseKey = stringPreferencesKey("phase")
    private val processedKey = intPreferencesKey("processed")
    private val totalKey = intPreferencesKey("total")
    private val deletedKey = intPreferencesKey("deleted")
    private val freedKey = longPreferencesKey("freed")
    private val keptKey = intPreferencesKey("kept")

    override val state: Flow<CoverCleanupState> = context.coverCleanupDataStore.data.map { prefs ->
        when (prefs[phaseKey]) {
            PHASE_RUNNING -> CoverCleanupState.Running(
                processed = prefs[processedKey] ?: 0,
                total = prefs[totalKey] ?: 0,
            )
            PHASE_DONE -> CoverCleanupState.Done(
                filesDeleted = prefs[deletedKey] ?: 0,
                bytesFreed = prefs[freedKey] ?: 0L,
                filesKept = prefs[keptKey] ?: 0,
            )
            else -> CoverCleanupState.Idle
        }
    }

    override suspend fun setRunning(processed: Int, total: Int) {
        context.coverCleanupDataStore.edit {
            it[phaseKey] = PHASE_RUNNING
            it[processedKey] = processed
            it[totalKey] = total
        }
    }

    override suspend fun setDone(filesDeleted: Int, bytesFreed: Long, filesKept: Int) {
        context.coverCleanupDataStore.edit {
            it[phaseKey] = PHASE_DONE
            it[deletedKey] = filesDeleted
            it[freedKey] = bytesFreed
            it[keptKey] = filesKept
        }
    }

    override suspend fun setIdle() {
        context.coverCleanupDataStore.edit { it[phaseKey] = PHASE_IDLE }
    }

    private companion object {
        const val PHASE_IDLE = "idle"
        const val PHASE_RUNNING = "running"
        const val PHASE_DONE = "done"
    }
}
