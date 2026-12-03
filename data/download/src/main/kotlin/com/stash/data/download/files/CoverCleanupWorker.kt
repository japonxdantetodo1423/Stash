package com.stash.data.download.files

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * Library Health's "Delete stored cover copies" (#928 storage modes), as a
 * WorkManager job: the run survives the process. Android can kill the app
 * mid-pass and the job is simply re-run — the pass is idempotent (rows
 * already cleared clear again as no-ops, files already deleted are not in
 * the directory any more), and its progress lives on disk
 * ([CoverCleanupStateStore]), so the screens show the run where it stands
 * rather than forgetting it was ever going.
 *
 * All the work is [DownloadedCoverCleanupManager.runOnce]; this class is
 * only the WorkManager shape around it, so the manager's tests exercise
 * the run directly the way they always have.
 *
 * Expedited, no constraints: like the downloaded-art backfill, the pass is
 * local disk and database work that never needs to wait on the network.
 */
@HiltWorker
class CoverCleanupWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val manager: DownloadedCoverCleanupManager,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result =
        if (manager.runOnce()) Result.success() else Result.retry()

    companion object {
        /** The unique name [DownloadedCoverCleanupManager.start] enqueues under (KEEP). */
        const val UNIQUE_WORK_NAME = "downloaded_cover_cleanup"
    }
}
