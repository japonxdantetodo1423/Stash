package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.stash.core.model.AlbumCoverStorageMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** Dedicated DataStore for the album-cover storage mode (Library & Storage picks it). */
private val Context.albumCoverStorageDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "album_cover_storage_preference",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * Where downloaded tracks' covers are kept (#928): durable copies in
 * `filesDir/downloaded_art/`, the picture embedded in each audio file, or
 * the embedded picture with a durable copy only as backup. Read by
 * [com.stash.data.download.files.DownloadedCoverPolicy], the
 * downloaded-art backfill, and Library & Storage's picker.
 *
 * Default [AlbumCoverStorageMode.ORIGINAL] — a fresh install reads covers
 * from the audio files themselves; a stored name this build doesn't know
 * (an older install's future) reads back as that default rather than
 * crashing the reader. The mode the user picks is kept across exits and
 * restarts by this DataStore — nothing in the app ever resets it.
 */
@Singleton
class AlbumCoverStoragePreference @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val modeKey = stringPreferencesKey("mode")

    /**
     * The mode the last downloaded-art backfill ran under. A mode switch
     * makes the rows that were checked under the old one worth checking
     * again: a row stamped with the "" checked-and-none sentinel means
     * "no cover found under that mode", not "no cover, ever" — under a
     * different mode it may well find one (the remote cover, a copy).
     */
    private val appliedModeKey = stringPreferencesKey("applied_mode")

    val mode: Flow<AlbumCoverStorageMode> = context.albumCoverStorageDataStore.data.map { prefs ->
        prefs[modeKey]
            ?.let { stored -> AlbumCoverStorageMode.entries.firstOrNull { it.name == stored } }
            ?: AlbumCoverStorageMode.ORIGINAL
    }

    suspend fun current(): AlbumCoverStorageMode = mode.first()

    suspend fun setMode(value: AlbumCoverStorageMode) {
        context.albumCoverStorageDataStore.edit { it[modeKey] = value.name }
    }

    /**
     * The mode the last backfill ran under, or null when it never ran.
     */
    suspend fun appliedMode(): AlbumCoverStorageMode? = context.albumCoverStorageDataStore.data
        .map { prefs -> prefs[appliedModeKey] }
        .first()
        ?.let { stored -> AlbumCoverStorageMode.entries.firstOrNull { it.name == stored } }

    /**
     * Records the mode a backfill pass just ran under, so the next one
     * knows whether the rows it stamped are worth re-checking.
     */
    suspend fun markApplied(value: AlbumCoverStorageMode) {
        context.albumCoverStorageDataStore.edit { it[appliedModeKey] = value.name }
    }

    /**
     * Whether the mode changed since the last backfill pass: the rows
     * stamped with the checked-and-none sentinel under the old mode are
     * worth another look (a different mode can find what that one did
     * not).
     */
    suspend fun modeChangedSinceApplied(): Boolean = appliedMode() != current()
}
