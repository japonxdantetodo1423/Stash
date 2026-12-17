package com.stash.data.download.files

import android.content.Context
import android.util.Log
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import com.stash.core.data.db.dao.LibraryArtDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.prefs.AlbumCoverStoragePreference
import com.stash.core.model.AlbumCoverStorageMode
import com.stash.data.download.backfill.DownloadedArtBackfillScheduler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a Cleanup run is doing right now (Library Health's Album covers
 * section shows it): [Running] carries the unique-file progress the user
 * watches, [Done] the totals the run ended with.
 */
sealed interface CoverCleanupState {
    data object Idle : CoverCleanupState
    data class Running(val processed: Int, val total: Int) : CoverCleanupState
    /**
     * The run ended. [filesKept] counts the files that were NOT deleted
     * because a song still points at them (or the row could not be
     * cleared): they still take space, and the user is told so.
     */
    data class Done(val filesDeleted: Int, val bytesFreed: Long, val filesKept: Int = 0) : CoverCleanupState
}

/**
 * Library Health's "Delete stored cover copies" (#928 storage modes): the
 * one place the durable covers in `filesDir/downloaded_art/` are removed
 * wholesale. Only offered while Album cover storage is "Read from audio
 * files" — while any mode still writes copies, deleting them would fight
 * the writer. The rows' addresses are cleared first, so no row is left
 * pointing at a file that is about to go; pictures embedded in the audio
 * files themselves are never touched (the whole point of the mode), and
 * after the run the downloaded-art backfill re-derives each row under the
 * mode then in force.
 *
 * The run itself is a WorkManager job ([CoverCleanupWorker]) and its state
 * lives on disk ([CoverCleanupStateStore]), so both outlive the process:
 * Android can kill the app mid-run and WorkManager resumes it, while the
 * screens re-read the store and show the run where it stands instead of
 * forgetting it was ever going. A @Singleton facade (instantiated inline,
 * like LikeCoordinator — no Hilt qualifier exists in this codebase): the
 * storage picker stays locked while the run works ([state] is what both
 * screens watch), and [start] is the one place the job is asked for.
 */
@Singleton
class DownloadedCoverCleanupManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val trackDao: TrackDao,
    private val libraryArtDao: LibraryArtDao,
    private val coverStore: DownloadedCoverStore,
    private val preference: AlbumCoverStoragePreference,
    private val backfillScheduler: DownloadedArtBackfillScheduler,
    private val stateStore: CoverCleanupStateStore,
) {
    /**
     * The run's state, cold from disk and warmed into a [StateFlow] for the
     * screens (Library Health shows it, Library & Storage locks the mode
     * picker on it). The relay scope only ever carries DataStore emissions;
     * the run itself is WorkManager's, not this scope's.
     */
    val state: StateFlow<CoverCleanupState> = stateStore.state.stateIn(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = CoverCleanupState.Idle,
    )

    /**
     * Asks for the run. [ExistingWorkPolicy.KEEP] is the claim: a second
     * ask while the job is enqueued or running is a no-op, atomically —
     * the in-process flag this used to need cannot survive the process,
     * and WorkManager's unique-work table can.
     */
    fun start() {
        WorkManager.getInstance(context).enqueueUniqueWork(
            CoverCleanupWorker.UNIQUE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<CoverCleanupWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build(),
        )
    }

    /**
     * One whole pass, the body [CoverCleanupWorker] runs (and the manager's
     * tests run directly): idempotent and resumable — rows already cleared
     * clear again as no-ops, files already deleted are simply not in the
     * directory any more — so a run interrupted by process death and re-run
     * by WorkManager picks up where the directory stands rather than
     * starting from a wrong assumption.
     *
     * @return true when the pass completed (or was refused); false when it
     * broke in a way worth a retry, so the worker maps it to
     * `Result.retry()` and WorkManager's backoff spaces the next attempt.
     */
    internal suspend fun runOnce(): Boolean = withContext(Dispatchers.IO) {
        if (runCatching { preference.current() }.getOrNull() != AlbumCoverStorageMode.ORIGINAL) {
            Log.w(TAG, "cleanup requested outside Read-from-audio-files mode; ignored")
            runCatching { stateStore.setIdle() }
                .onFailure { e -> Log.w(TAG, "recording the refused cleanup failed: ${e.message}") }
            return@withContext true
        }
        runCatching { stateStore.setRunning(0, 0) }
            .onFailure { e -> Log.w(TAG, "recording the cleanup start failed: ${e.message}") }
        try {
            val durablePrefix = coverStore.dir.absolutePath + File.separator
            // Rows first: every address into the durable store is cleared, so
            // the rows fall back to their remote URL (and the backfill
            // re-derives them) — never onto a file that is about to go. An
            // "embedded:" address is the audio file's own picture, not a
            // stored copy: the prefix check leaves those rows alone.
            //
            // A row that could NOT be cleared is remembered: its file stays.
            // Deleting it would leave that song pointing at a picture that
            // is not there any more — the one way this run could make the
            // library worse than before it.
            val failedToClear = mutableSetOf<String>()
            trackDao.distinctAlbumArtPaths()
                .filter { it.startsWith(durablePrefix) }
                .forEach { path ->
                    runCatching { trackDao.clearAlbumArtPath(path) }
                        .onFailure { e ->
                            if (e is CancellationException) throw e
                            failedToClear += path
                            Log.w(TAG, "clearing $path failed: ${e.message}")
                        }
                }
            // And whatever still points into the store after that pass - a
            // row that was written again meanwhile, a clear that did not
            // take - keeps its file too.
            var referencesVerifiable = true
            val stillReferenced = runCatching {
                trackDao.distinctAlbumArtPaths().filter { it.startsWith(durablePrefix) }.toSet()
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                // The check itself failed, and an unverifiable database
                // never decides a deletion: every file keeps its place.
                // The rows whose clear failed are not the whole story — a
                // row written again meanwhile, or a clear that did not
                // take, is invisible to them — so "keep everything" is
                // the only safe answer, exactly what the old comment
                // promised and the old fallback did not do. A leftover
                // cover file is harmless; a whole album's lost covers are
                // not.
                Log.w(TAG, "checking the remaining cover references failed: " + e.message)
                referencesVerifiable = false
                emptySet()
            }
            // Files last, one by one: progress is honest (the counter is
            // unique files, not songs — one album's songs share a file), and
            // an interrupted run leaves a restorable state: rows already
            // cleared, the not-yet-deleted files simply finished by the next
            // run. A `.tmp` is a writer's half-written cover, not a cover:
            // only one older than DownloadedCoverStore.TMP_AGE_MS is a dead
            // writer's leftover and goes with the rest — a young one may be
            // a save in flight on another thread, and deleting it under the
            // writer would fail that save (audit C1: the store's own sweep
            // uses the same age for the same reason).
            val tmpStaleBefore = System.currentTimeMillis() - DownloadedCoverStore.TMP_AGE_MS
            val files = coverStore.dir.listFiles()
                ?.filter { file ->
                    file.isFile && file.name.startsWith(DownloadedCoverStore.PREFIX) &&
                        (!file.name.endsWith(DownloadedCoverStore.TMP_SUFFIX) || file.lastModified() < tmpStaleBefore)
                }
                .orEmpty()
                .sortedBy { it.name }
            if (files.isEmpty()) {
                runCatching { stateStore.setDone(0, 0L, 0) }
                    .onFailure { e -> Log.w(TAG, "recording the empty cleanup result failed: ${e.message}") }
                return@withContext true
            }
            var processed = 0
            var deleted = 0
            var freed = 0L
            var kept = 0
            for (file in files) {
                val bytes = file.length()
                // A file a song still shows stays: a leftover cover copy is
                // harmless, a song with no cover at all is not. And while
                // the references could not be verified, every file stays:
                // kept is the only answer an unknown database gives. The
                // bulk check above is a snapshot, so each delete re-asks the
                // live database first (audit C2/F4): a save that stamped its
                // durable copy after the snapshot — a straggling download
                // finishing while this pass runs — must not lose the file
                // to a decision made before the row existed. A re-check
                // that itself fails keeps the file, like the bulk one does.
                val inUse = !referencesVerifiable ||
                    file.absolutePath in failedToClear ||
                    file.absolutePath in stillReferenced ||
                    runCatching { libraryArtDao.countTracksWithAlbumArtPath(file.absolutePath) > 0 }
                        .getOrElse { e ->
                            if (e is CancellationException) throw e
                            Log.w(TAG, "re-checking the references for ${file.name} failed; the file stays: " + e.message)
                            true
                        }
                if (inUse) {
                    kept++
                } else if (runCatching { file.delete() }.getOrDefault(false)) {
                    deleted++
                    freed += bytes
                } else {
                    // The delete failed: the file is still there, and the
                    // user is told the space was not freed.
                    kept++
                    Log.w(TAG, "deleting ${file.name} failed; it is still there")
                }
                processed++
                // Every step lands on disk, so a screen opened mid-run (or
                // after the process died) reads exactly where the pass
                // stands — the persistence the in-memory flow lacked.
                runCatching { stateStore.setRunning(processed, files.size) }
                    .onFailure { e -> Log.w(TAG, "recording the cleanup progress failed: ${e.message}") }
            }
            runCatching { stateStore.setDone(deleted, freed, kept) }
                .onFailure { e -> Log.w(TAG, "recording the cleanup result failed: ${e.message}") }
            // The cleared rows are re-derived under the mode in force
            // (read-from-audio-files: each file's own picture). Idempotent
            // and self-draining, so a failed enqueue only delays it to the
            // next version's sweep.
            runCatching { backfillScheduler.requestBackfillNow() }
                .onFailure { e -> Log.w(TAG, "re-enqueuing the cover backfill after cleanup failed: ${e.message}") }
            true
        } catch (e: CancellationException) {
            // The worker was stopped, not failed: WorkManager keeps the job
            // enqueued and re-runs it, so the on-disk state deliberately
            // stays where the pass left it — Running is still the truth.
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "cleanup failed: ${e.message}")
            runCatching { stateStore.setIdle() }
                .onFailure { e2 -> Log.w(TAG, "recording the failed cleanup failed: ${e2.message}") }
            false
        }
    }

    private companion object {
        private const val TAG = "CoverCleanup"
    }
}
