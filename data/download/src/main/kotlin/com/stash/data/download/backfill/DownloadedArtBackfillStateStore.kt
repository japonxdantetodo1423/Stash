package com.stash.data.download.backfill

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** Dedicated DataStore for the downloaded-art backfill's sweep state. */
private val Context.downloadedArtBackfillDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "downloaded_art_backfill_state",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * The downloaded-art backfill's state, on disk (#928): the sweep is a
 * WorkManager worker, so the progress Library Health's "Missing album
 * covers" row shows has to survive the process — Android can kill the app
 * mid-sweep, the worker resumes, and the screen re-reads this store and
 * picks the story up where it stands.
 *
 * The shape is [DownloadedArtBackfillState]: [setRunning] carries the
 * sweep's row progress as it goes, [setDone] the totals it ended with,
 * [setIdle] clears the slate (a finished read-back, a refused sweep).
 *
 * An interface so the worker's tests run against a plain in-memory fake —
 * a DataStore wants a real Context.
 */
interface DownloadedArtBackfillStateStore {
    /** The latest state, cold from disk — replayed to every new collector. */
    val state: Flow<DownloadedArtBackfillState>

    suspend fun setRunning(processed: Int, total: Int)

    suspend fun setDone(addressed: Int, stillMissing: Int)

    suspend fun setIdle()
}

/**
 * The on-disk store: one small DataStore file, rewritten once per batch
 * (the same write cadence the cleanup's state store uses per file). A
 * store this build doesn't recognise reads back as
 * [DownloadedArtBackfillState.Idle] rather than crashing the reader.
 */
@Singleton
class DataStoreDownloadedArtBackfillStateStore @Inject constructor(
    @ApplicationContext private val context: Context,
) : DownloadedArtBackfillStateStore {

    private val phaseKey = stringPreferencesKey("phase")
    private val processedKey = intPreferencesKey("processed")
    private val totalKey = intPreferencesKey("total")
    private val addressedKey = intPreferencesKey("addressed")
    private val stillMissingKey = intPreferencesKey("stillMissing")

    override val state: Flow<DownloadedArtBackfillState> =
        context.downloadedArtBackfillDataStore.data.map { prefs ->
            when (prefs[phaseKey]) {
                PHASE_RUNNING -> DownloadedArtBackfillState.Running(
                    processed = prefs[processedKey] ?: 0,
                    total = prefs[totalKey] ?: 0,
                )
                PHASE_DONE -> DownloadedArtBackfillState.Done(
                    addressed = prefs[addressedKey] ?: 0,
                    stillMissing = prefs[stillMissingKey] ?: 0,
                )
                else -> DownloadedArtBackfillState.Idle
            }
        }

    override suspend fun setRunning(processed: Int, total: Int) {
        context.downloadedArtBackfillDataStore.edit {
            it[phaseKey] = PHASE_RUNNING
            it[processedKey] = processed
            it[totalKey] = total
        }
    }

    override suspend fun setDone(addressed: Int, stillMissing: Int) {
        context.downloadedArtBackfillDataStore.edit {
            it[phaseKey] = PHASE_DONE
            it[addressedKey] = addressed
            it[stillMissingKey] = stillMissing
        }
    }

    override suspend fun setIdle() {
        context.downloadedArtBackfillDataStore.edit { it[phaseKey] = PHASE_IDLE }
    }

    private companion object {
        const val PHASE_IDLE = "idle"
        const val PHASE_RUNNING = "running"
        const val PHASE_DONE = "done"
    }
}
