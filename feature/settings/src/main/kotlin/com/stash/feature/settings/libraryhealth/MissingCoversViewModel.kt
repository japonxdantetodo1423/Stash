package com.stash.feature.settings.libraryhealth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.db.dao.LibraryArtDao
import com.stash.data.download.backfill.DownloadedArtBackfillScheduler
import com.stash.data.download.backfill.DownloadedArtBackfillState
import com.stash.data.download.backfill.DownloadedArtBackfillStateStore
import dagger.hilt.android.lifecycle.HiltViewModel
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Library Health's "Missing album covers" row (#928): how many downloaded
 * tracks carry no cover at all (the sweep's own selection is the worker's
 * business), the sweep's live progress when one is going, and the one ask
 * — [DownloadedArtBackfillScheduler.requestBackfillNow], which re-checks
 * every unchecked row (and the checked-and-none ones: it resets the
 * sentinels first) under the storage mode in force.
 */
@HiltViewModel
class MissingCoversViewModel @Inject constructor(
    private val libraryArtDao: LibraryArtDao,
    private val scheduler: DownloadedArtBackfillScheduler,
    stateStore: DownloadedArtBackfillStateStore,
) : ViewModel() {

    val state: StateFlow<DownloadedArtBackfillState> = stateStore.state.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = DownloadedArtBackfillState.Idle,
    )

    /** How many downloaded tracks have no cover; null while the count runs. */
    private val _missing = MutableStateFlow<Int?>(null)
    val missing: StateFlow<Int?> = _missing.asStateFlow()

    init {
        refreshCount()
        // A sweep that just ended (back to Idle, or onto its Done totals)
        // changed the count: re-read it, so the row the user is looking at
        // tells the story the sweep left behind.
        viewModelScope.launch {
            state.filterIsInstance<DownloadedArtBackfillState.Done>().collect { refreshCount() }
        }
    }

    /** Re-reads the no-cover count — on entry and after every finished sweep. */
    fun refreshCount() {
        viewModelScope.launch {
            _missing.value = runCatching { libraryArtDao.countTracksWithoutCoverAddress() }
                .onFailure { e -> Log.w(TAG, "counting the tracks without a cover failed: ${e.message}") }
                .getOrNull()
        }
    }

    /** The button: re-check every row without a cover, right now. */
    fun startBackfill() {
        viewModelScope.launch {
            runCatching { scheduler.requestBackfillNow() }
                .onFailure { e -> Log.w(TAG, "requesting the cover backfill failed: ${e.message}") }
        }
    }

    private companion object {
        const val TAG = "MissingCovers"
    }
}
