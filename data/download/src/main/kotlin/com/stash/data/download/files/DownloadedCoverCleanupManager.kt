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
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a Cleanup run is doing right now (Library Health's Album covers
 * section shows it): [Running] carries the unique-file progress the user
 * watches, [Done] the totals the run ended with — including the files that
 * are still on storage, so a partially-failed run cannot read as success.
 */
sealed interface CoverCleanupState {
    data object Idle : CoverCleanupState
    data class Running(val processed: Int, val total: Int) : CoverCleanupState {
        /** The whole-run percentage the screen shows next to the counter. */
        val percent: Int get() = if (total <= 0) 0 else (processed * 100 / total).coerceIn(0, 100)
    }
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
 * delete, because a row still carrying that address means the file it names
 * is still in use. The same honesty applies to a delete that fails outright
 * — [Done.filesRemaining] counts both, so the user sees how many cover
 * files are still on storage and can run Cleanup again.
 *
 * ## A run survives the process
 * The run marks `filesDir/cover_cleanup.pending` before it starts and
 * removes it only when it finishes; the next app start
 * ([com.stash.app.StashApplication] calls [resumeIfNeeded]) sees the marker
 * and finishes the sweep. That is safe because the run is idempotent:
 * cleared rows stay cleared, deleted files stay deleted — resuming simply
 * completes the remainder. (The in-session [state] is still a
 * `StateFlow` on the manager's own scope, so a run outlives the Library
 * Health screen exactly as before.)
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

    /** Whether the storage-mode picker should hold still (Library & Storage watches this). */
    val running: Boolean get() = _state.value is CoverCleanupState.Running

    /**
     * Starts the run. A no-op while one is already going, and outside
     * [AlbumCoverStorageMode.ORIGINAL] — the UI only offers it there; this
     * is the guard behind the UI.
     */
    fun start() {
        if (running) return
        scope.launch { run() }
    }

    /**
     * Finishes a run a dead process left behind: the pending marker is
     * removed only by a run that completed, so its presence means work is
     * left (rows still to clear, files still to delete). No-op while a run
     * is live or when the mode no longer allows a run — the marker then
     * goes (the manual offer in Library Health stays for when it does).
     */
    fun resumeIfNeeded() {
        if (running) return
        if (!runCatching { pendingMarker.exists() }.getOrDefault(false)) return
        start()
    }

    /**
     * `filesDir/cover_cleanup.pending` — the durable "a run is (or was) in
     * flight". Its parent is the store's parent, so no sweep of the art
     * directory itself can take it.
     */
    private val pendingMarker: File
        get() = File(coverStore.dir.parentFile, PENDING_MARKER_NAME)

    private suspend fun run() {
        if (runCatching { preference.current() }.getOrNull() != AlbumCoverStorageMode.ORIGINAL) {
            Log.w(TAG, "cleanup requested outside Read-from-audio-files mode; ignored")
            // A pending marker from an interrupted run is moot in this mode:
            // the resumed run would be refused here too. Drop it; the UI
            // offer stays for a manual run once the mode allows one again.
            runCatching { pendingMarker.delete() }
            return
        }
        // Durable "in flight", before anything changes: a process death
        // mid-run leaves it behind, and the next app start resumes.
        runCatching {
            pendingMarker.parentFile?.mkdirs()
            if (!pendingMarker.exists()) pendingMarker.createNewFile()
        }
        _state.value = CoverCleanupState.Running(0, 0)
        try {
            val durablePrefix = coverStore.dir.absolutePath + File.separator
            // Rows first: every address into the durable store is cleared, so
            // the rows fall back to their remote URL (and the backfill
            // re-derives them) — never onto a file that is about to go. An
            // "embedded:" address is the audio file's own picture, not a
            // stored copy: the prefix check leaves those rows alone. A path
            // whose clear fails is remembered and its file kept — a row that
            // still records the address still uses the file.
            val distinct = withContext(Dispatchers.IO) { trackDao.distinctAlbumArtPaths() }
            val uncleared = mutableSetOf<String>()
            withContext(Dispatchers.IO) {
                distinct.filter { it.startsWith(durablePrefix) }
                    .forEach { path ->
                        try {
                            trackDao.clearAlbumArtPath(path)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            uncleared += path
                            Log.w(TAG, "clearing $path failed; its file is kept: ${e.message}")
                        }
                    }
            }
            // Files last, one by one: progress is honest (the counter is
            // unique files, not songs — one album's songs share a file), and
            // an interrupted run leaves a restorable state: rows already
            // cleared, the not-yet-deleted files simply finished by the next
            // run. A `.tmp` swept here is a dead writer's leftover, not a
            // cover; it goes with the rest. A delete that fails is counted,
            // not swallowed — [CoverCleanupState.Done.filesRemaining] tells
            // the user how much is still on storage.
            val files = coverStore.dir.listFiles()
                ?.filter { it.isFile && it.name.startsWith(DownloadedCoverStore.PREFIX) }
                .orEmpty()
                .sortedBy { it.name }
            var processed = 0
            var deleted = 0
            var freed = 0L
            var remaining = 0
            for (file in files) {
                if (file.absolutePath !in uncleared) {
                    val bytes = file.length()
                    if (runCatching { file.delete() }.getOrDefault(false)) {
                        deleted++
                        freed += bytes
                    } else {
                        remaining++
                        Log.w(TAG, "deleting ${file.name} failed; it stays on storage")
                    }
                } else {
                    remaining++
                }
                processed++
                _state.value = CoverCleanupState.Running(processed, files.size)
            }
            _state.value = CoverCleanupState.Done(deleted, freed, remaining)
            // The cleared rows are re-derived under the mode in force
            // (read-from-audio-files: each file's own picture). Idempotent
            // and self-draining, so a failed enqueue only delays it to the
            // next version's sweep.
            try {
                backfillScheduler.requestBackfillNow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "re-enqueuing the cover backfill after cleanup failed: ${e.message}")
            }
        } catch (e: CancellationException) {
            _state.value = CoverCleanupState.Idle
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "cleanup failed: ${e.message}")
            _state.value = CoverCleanupState.Idle
        } finally {
            // Done removes the marker (nothing left to resume); Idle after a
            // failure KEEPS it, so the next app start resumes the remainder.
            if (_state.value is CoverCleanupState.Done) {
                runCatching { pendingMarker.delete() }
            }
        }
    }

    companion object {
        private const val TAG = "CoverCleanup"

        /** Next to the store's directory (`filesDir`), out of the sweep's way. */
        const val PENDING_MARKER_NAME = "cover_cleanup.pending"
    }
}
