package com.stash.data.download.files

import android.content.Context
import android.util.Log
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a Cleanup run is doing right now (Library Health's Album covers
 * section shows it): [Running] carries the unique-file progress the user
 * watches — with the whole-run [Running.percent] the screen shows next to
 * the counter — and [Done] the totals the run ended with, including the
 * files that are still on storage, so a partially-failed run cannot read
 * as success.
 */
sealed interface CoverCleanupState {
    data object Idle : CoverCleanupState
    data class Running(val processed: Int, val total: Int) : CoverCleanupState {
        /** The whole-run percentage the screen shows next to the counter. */
        val percent: Int get() = if (total <= 0) 0 else (processed * 100 / total).coerceIn(0, 100)
    }
    /**
     * The run ended. [filesRemaining] counts the files that were NOT
     * deleted — a row still pointed at them (its clear failed, or it was
     * written again meanwhile), or the delete itself failed: they still
     * take space, the user is told so, and the offer stays up for a
     * retry.
     */
    data class Done(val filesDeleted: Int, val bytesFreed: Long, val filesRemaining: Int) : CoverCleanupState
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
 * ## A file is never deleted while a row may still point at it
 * A path whose [TrackDao.clearAlbumArtPath] fails (locked database, disk
 * error) keeps its file: the run records it as uncleared and skips the
 * delete, because a row still carrying that address means the file it
 * names is still in use. Whatever still points into the store after the
 * clearing pass — a row written again meanwhile, a clear that did not
 * take — keeps its file for the same reason, and [Done.filesRemaining]
 * counts every one of them, so the user sees how many cover files are
 * still on storage and can run Cleanup again.
 *
 * ## A run survives the process
 * The run itself is a WorkManager job ([CoverCleanupWorker]) and its
 * state lives on disk ([CoverCleanupStateStore]), so both outlive the
 * process: Android can kill the app mid-run and WorkManager simply re-runs
 * the idempotent pass (rows already cleared clear again as no-ops, files
 * already deleted are not in the directory any more), while the screens
 * re-read the store and show the run where it stands instead of forgetting
 * it was ever going. [start] is the one place the job is asked for;
 * [ExistingWorkPolicy.KEEP] is the claim that makes a second ask while one
 * is enqueued or running a no-op — the in-process flag this used to need
 * could not survive the process, and WorkManager's unique-work table can —
 * and [resumeIfNeeded] is the app-start safety net for a run whose job
 * WorkManager can no longer reach.
 *
 * ## The image caches go with the files
 * A cover deleted here can still be drawn from Coil's memory and disk
 * caches, keyed by the very address that was just cleared — the "deleted
 * cover reappears offline" symptom. So a run that deleted anything asks
 * [DownloadedArtCachePurger] to drop both caches before it reports its
 * totals: anything on screen re-reads what its row now points at.
 *
 * A @Singleton facade (instantiated inline, like LikeCoordinator — no Hilt
 * qualifier exists in this codebase): the storage picker stays locked
 * while the run works ([state] is what both screens watch).
 */
@Singleton
class DownloadedCoverCleanupManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val trackDao: TrackDao,
    private val coverStore: DownloadedCoverStore,
    private val preference: AlbumCoverStoragePreference,
    private val backfillScheduler: DownloadedArtBackfillScheduler,
    private val stateStore: CoverCleanupStateStore,
    private val artCachePurger: DownloadedArtCachePurger,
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
     * Finishes a run a dead process left behind, the way app start asks
     * ([com.stash.app.StashApplication]): WorkManager re-runs an interrupted
     * job on its own, so this is only the safety net for the runs it cannot
     * reach — a job whose retry budget ran out, or a queue lost to a force
     * stop — recognised by the state a pass left on disk saying it never
     * ended. The re-ask is [start]'s [ExistingWorkPolicy.KEEP]: a job that
     * IS still enqueued or running makes it a no-op, and a slate that reads
     * anything but Running (a finished run, a clean start) asks for nothing.
     */
    suspend fun resumeIfNeeded() {
        val onDisk = runCatching { stateStore.state.first() }.getOrNull() ?: return
        if (onDisk is CoverCleanupState.Running) start()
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
                            Log.w(TAG, "clearing $path failed; its file is kept: ${e.message}")
                        }
                }
            // And whatever still points into the store after that pass - a
            // row that was written again meanwhile, a clear that did not
            // take - keeps its file too.
            val stillReferenced = runCatching {
                trackDao.distinctAlbumArtPaths().filter { it.startsWith(durablePrefix) }.toSet()
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                // The check itself failed: keep everything, a leftover file
                // is harmless and a whole album's lost covers are not.
                Log.w(TAG, "checking the remaining cover references failed: " + e.message)
                failedToClear.toSet()
            }
            // Files last, one by one: progress is honest (the counter is
            // unique files, not songs — one album's songs share a file), and
            // an interrupted run leaves a restorable state: rows already
            // cleared, the not-yet-deleted files simply finished by the next
            // run. A `.tmp` swept here is a dead writer's leftover, not a
            // cover; it goes with the rest. A delete that fails is counted,
            // not swallowed — the totals tell the user how much is still on
            // storage.
            val files = coverStore.dir.listFiles()
                ?.filter { it.isFile && it.name.startsWith(DownloadedCoverStore.PREFIX) }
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
            var remaining = 0
            for (file in files) {
                val bytes = file.length()
                // A file a song still shows stays: a leftover cover copy is
                // harmless, a song with no cover at all is not.
                val inUse = file.absolutePath in failedToClear || file.absolutePath in stillReferenced
                if (inUse) {
                    remaining++
                } else if (runCatching { file.delete() }.getOrDefault(false)) {
                    deleted++
                    freed += bytes
                } else {
                    // The delete failed: the file is still there, and the
                    // user is told the space was not freed.
                    remaining++
                    Log.w(TAG, "deleting ${file.name} failed; it is still there")
                }
                processed++
                // Every step lands on disk, so a screen opened mid-run (or
                // after the process died) reads exactly where the pass
                // stands — the persistence the in-memory flow lacked.
                runCatching { stateStore.setRunning(processed, files.size) }
                    .onFailure { e -> Log.w(TAG, "recording the cleanup progress failed: ${e.message}") }
            }
            runCatching { stateStore.setDone(deleted, freed, remaining) }
                .onFailure { e -> Log.w(TAG, "recording the cleanup result failed: ${e.message}") }
            // The image caches go with the files: a cover Coil still holds
            // (memory or disk, keyed by the address just cleared) would keep
            // drawing a picture whose file is gone — the "deleted cover
            // reappears offline" symptom. Only a run that deleted something
            // needs the ask.
            if (deleted > 0) {
                runCatching { artCachePurger.purgeCovers() }
                    .onFailure { e -> Log.w(TAG, "purging the image caches after cleanup failed: ${e.message}") }
            }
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
