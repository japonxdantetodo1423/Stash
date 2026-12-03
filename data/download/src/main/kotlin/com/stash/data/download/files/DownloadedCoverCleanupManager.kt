package com.stash.data.download.files

import android.util.Log
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.prefs.AlbumCoverStoragePreference
import com.stash.core.model.AlbumCoverStorageMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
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
 * A @Singleton with its own app-lifetime scope (instantiated inline, like
 * LikeCoordinator — no Hilt qualifier exists in this codebase): the run
 * must outlive the Library Health screen, and the storage picker stays
 * locked while it works ([state] is what both screens watch).
 */
@Singleton
class DownloadedCoverCleanupManager @Inject constructor(
    private val trackDao: TrackDao,
    private val coverStore: DownloadedCoverStore,
    private val preference: AlbumCoverStoragePreference,
    private val backfillScheduler: com.stash.data.download.backfill.DownloadedArtBackfillScheduler,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<CoverCleanupState>(CoverCleanupState.Idle)
    val state: StateFlow<CoverCleanupState> = _state.asStateFlow()

    /** The claim [start] takes before launching, so a second start is a no-op. */
    private val inFlight = AtomicBoolean(false)

    /**
     * Whether a run is in flight — the storage-mode picker holds still while
     * it works (Library & Storage watches this).
     *
     * The flag, not the state: [start] claims it before the coroutine runs,
     * so two taps in the same instant cannot both start a run (the state
     * only turns [CoverCleanupState.Running] once the coroutine is
     * scheduled).
     */
    val running: Boolean get() = inFlight.get()

    /**
     * Starts the run. A no-op while one is already going, and outside
     * [AlbumCoverStorageMode.ORIGINAL] — the UI only offers it there; this
     * is the guard behind the UI.
     */
    fun start() {
        if (!inFlight.compareAndSet(false, true)) return
        scope.launch {
            try {
                run()
            } finally {
                inFlight.set(false)
            }
        }
    }

    private suspend fun run() {
        if (runCatching { preference.current() }.getOrNull() != AlbumCoverStorageMode.ORIGINAL) {
            Log.w(TAG, "cleanup requested outside Read-from-audio-files mode; ignored")
            return
        }
        _state.value = CoverCleanupState.Running(0, 0)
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
            withContext(Dispatchers.IO) {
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
            // cover; it goes with the rest.
            val files = coverStore.dir.listFiles()
                ?.filter { it.isFile && it.name.startsWith(DownloadedCoverStore.PREFIX) }
                .orEmpty()
                .sortedBy { it.name }
            if (files.isEmpty()) {
                _state.value = CoverCleanupState.Done(0, 0L, 0)
                return
            }
            var processed = 0
            var deleted = 0
            var freed = 0L
            var kept = 0
            for (file in files) {
                val bytes = file.length()
                // A file a song still shows stays: a leftover cover copy is
                // harmless, a song with no cover at all is not.
                val inUse = file.absolutePath in failedToClear || file.absolutePath in stillReferenced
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
                _state.value = CoverCleanupState.Running(processed, files.size)
            }
            _state.value = CoverCleanupState.Done(deleted, freed, kept)
            // The cleared rows are re-derived under the mode in force
            // (read-from-audio-files: each file's own picture). Idempotent
            // and self-draining, so a failed enqueue only delays it to the
            // next version's sweep.
            runCatching { backfillScheduler.requestBackfillNow() }
                .onFailure { e -> Log.w(TAG, "re-enqueuing the cover backfill after cleanup failed: ${e.message}") }
        } catch (e: CancellationException) {
            _state.value = CoverCleanupState.Idle
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "cleanup failed: ${e.message}")
            _state.value = CoverCleanupState.Idle
        }
    }

    private companion object {
        private const val TAG = "CoverCleanup"
    }
}
