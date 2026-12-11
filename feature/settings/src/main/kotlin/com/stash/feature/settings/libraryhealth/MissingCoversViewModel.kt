package com.stash.feature.settings.libraryhealth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.db.dao.TrackDao
import com.stash.data.download.backfill.DownloadedArtBackfillScheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/**
 * Library Health's "Missing offline covers" row (#928): downloaded songs
 * whose row still has no cover address that works without internet — the
 * set [TrackDao.countTracksMissingCoverAddress] counts, the same set
 * [com.stash.data.download.backfill.DownloadedArtBackfillWorker] sweeps.
 *
 * The count is polled while the screen shows it, so the same number is the
 * button's "how many songs" and the run's live progress: a download press
 * starts the sweep ([DownloadedArtBackfillScheduler.requestBackfillNow]) and
 * the count goes down as the sweep stamps each row, against the count the
 * press started from.
 *
 * One COUNT query per poll (4 s) — indexed by `is_downloaded`, a full sweep
 * of the count over tens of thousands of rows costs milliseconds and only
 * runs while this screen is on.
 */
@HiltViewModel
class MissingCoversViewModel @Inject constructor(
    private val trackDao: TrackDao,
    private val backfillScheduler: DownloadedArtBackfillScheduler,
) : ViewModel() {

    /** Downloaded rows with no working cover address; 0 hides the row. */
    val missing: StateFlow<Int> = flow {
        while (true) {
            emit(runCatching { trackDao.countTracksMissingCoverAddress() }.getOrDefault(0))
            delay(4_000)
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = 0,
    )

    /** The count a download press started from; the run's progress denominator. */
    private val _startCount = MutableStateFlow(0)
    val startCount: StateFlow<Int> = _startCount.asStateFlow()

    /** Starts the cover sweep now; the polled count is its live progress. */
    fun downloadMissing() {
        _startCount.value = missing.value
        backfillScheduler.requestBackfillNow()
    }
}
