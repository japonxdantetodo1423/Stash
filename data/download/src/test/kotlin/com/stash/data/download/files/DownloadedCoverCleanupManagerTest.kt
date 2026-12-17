package com.stash.data.download.files

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.LibraryArtDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.prefs.AlbumCoverStoragePreference
import com.stash.core.model.AlbumCoverStorageMode
import com.stash.data.download.backfill.DownloadedArtBackfillScheduler
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

/**
 * Library Health's Cleanup (#928 storage modes): the run that clears every
 * row pointing into the durable cover store and then deletes the store's
 * files — offered only while covers are read from the audio files
 * ([AlbumCoverStorageMode.ORIGINAL]).
 *
 * The run is [DownloadedCoverCleanupManager.runOnce], the body
 * [CoverCleanupWorker] runs; the tests drive it directly, the way the
 * worker does, and read the run's story off a recording fake of
 * [CoverCleanupStateStore] — the interface exists for exactly this (a
 * DataStore wants a real Context), so every assertion lands on the walk the
 * screens watch, not only on the totals the run ends with. Under
 * test: rows clear before their files go, and only the durable ones (an
 * "embedded:" address or a remote URL is somebody else's); a file a song
 * still points at stays, whatever the keep reason; the state walk lands
 * on disk at every step; a run outside read-from-audio-files is refused;
 * a stopped worker is rethrown with the state left where the pass stood
 * (WorkManager re-runs it); a broken pass asks for a retry; and a resumed
 * run picks up where the directory stands.
 */
class DownloadedCoverCleanupManagerTest {

    @get:Rule val tmp = TemporaryFolder()

    private val trackDao = mockk<TrackDao>(relaxed = true)
    private val libraryArtDao = mockk<LibraryArtDao>(relaxed = true)
    private val backfillScheduler =
        mockk<DownloadedArtBackfillScheduler>(relaxed = true)
    private val storeDir by lazy { File(tmp.root, DownloadedCoverStore.DIR_NAME) }
    private val stateStore = RecordingCoverCleanupStateStore()

    private fun manager(mode: AlbumCoverStorageMode = AlbumCoverStorageMode.ORIGINAL): DownloadedCoverCleanupManager {
        val preference = mockk<AlbumCoverStoragePreference>()
        coEvery { preference.current() } returns mode
        // The context is only start()'s (WorkManager.getInstance); runOnce
        // never reads it, and these tests drive runOnce directly.
        return DownloadedCoverCleanupManager(
            context = mockk(relaxed = true),
            trackDao = trackDao,
            libraryArtDao = libraryArtDao,
            coverStore = DownloadedCoverStore(storeDir),
            preference = preference,
            backfillScheduler = backfillScheduler,
            stateStore = stateStore,
        )
    }

    private fun cover(name: String, bytes: Int = 100): File {
        storeDir.mkdirs()
        return File(storeDir, name).apply { writeBytes(ByteArray(bytes) { it.toByte() }) }
    }

    /** The state the run ended on, as Done — with a message that names the actual ending. */
    private fun lastDone(): CoverCleanupState.Done {
        val state = stateStore.recorded.last()
        check(state is CoverCleanupState.Done) { "the run ended at $state, not Done" }
        return state
    }

    @Test
    fun `rows into the store clear first, other addresses stay, and the files go`() = runBlocking {
        val shared = cover("cover_aaa.jpg")
        val lone = cover("cover_bbb.jpg", bytes = 150)
        val cleared = slot<String>()
        // The first read sees the rows that point into the store (plus the
        // addresses that belong to somebody else); the second — the check
        // of what is still referenced — sees none: the rows were cleared,
        // so the files are free to go.
        coEvery { trackDao.distinctAlbumArtPaths() } returnsMany listOf(
            listOf(
                shared.absolutePath,
                "embedded:/music/elsewhere.flac",
                "https://i.scdn.co/image/remote.jpg",
            ),
            emptyList(),
        )
        coEvery { trackDao.clearAlbumArtPath(capture(cleared)) } returns Unit

        val completed = manager().runOnce()

        assertThat(completed).isTrue()
        // Only the durable store's address was cleared — one clear for the
        // album's shared file, however many rows recorded it.
        assertThat(cleared.captured).isEqualTo(shared.absolutePath)
        coVerify(exactly = 1) { trackDao.clearAlbumArtPath(any()) }
        assertThat(shared.exists()).isFalse()
        assertThat(lone.exists()).isFalse()
        // Totals count unique files, and the freed bytes are the files' own.
        assertThat(lastDone()).isEqualTo(
            CoverCleanupState.Done(filesDeleted = 2, bytesFreed = 250L, filesKept = 0),
        )
        // The whole walk the screens watch: the opening (0 of 0), one step
        // per file, and the ending the totals come from.
        assertThat(stateStore.recorded).containsExactly(
            CoverCleanupState.Running(processed = 0, total = 0),
            CoverCleanupState.Running(processed = 1, total = 2),
            CoverCleanupState.Running(processed = 2, total = 2),
            CoverCleanupState.Done(filesDeleted = 2, bytesFreed = 250L, filesKept = 0),
        ).inOrder()
        // The cleared rows are re-derived under the mode in force.
        verify(exactly = 1) { backfillScheduler.requestBackfillNow() }
    }

    @Test
    fun `a cover a song still points at is kept, not deleted`() = runBlocking {
        val failedClear = cover("cover_aaa.jpg")
        val writtenAgain = cover("cover_bbb.jpg")
        // The first read: both rows point into the store. The first row's
        // clear fails (the database is locked); the second row's clear
        // succeeds — but the still-referenced check finds it written again
        // meanwhile. Both files keep their place.
        coEvery { trackDao.distinctAlbumArtPaths() } returnsMany listOf(
            listOf(failedClear.absolutePath, writtenAgain.absolutePath),
            listOf(writtenAgain.absolutePath),
        )
        coEvery { trackDao.clearAlbumArtPath(failedClear.absolutePath) } throws IllegalStateException("db locked")
        coEvery { trackDao.clearAlbumArtPath(writtenAgain.absolutePath) } returns Unit

        val completed = manager().runOnce()

        assertThat(completed).isTrue()
        assertThat(failedClear.exists()).isTrue()
        assertThat(writtenAgain.exists()).isTrue()
        val done = lastDone()
        assertThat(done.filesDeleted).isEqualTo(0)
        assertThat(done.filesKept).isEqualTo(2)
        assertThat(done.bytesFreed).isEqualTo(0L)
    }

    @Test
    fun `an empty store finishes Done with nothing deleted`() = runBlocking {
        storeDir.mkdirs()
        coEvery { trackDao.distinctAlbumArtPaths() } returns emptyList()

        val completed = manager().runOnce()

        assertThat(completed).isTrue()
        // The walk still passes through its opening (0 of 0) before the
        // empty ending: the screens see a run that opened and closed.
        assertThat(stateStore.recorded).containsExactly(
            CoverCleanupState.Running(processed = 0, total = 0),
            CoverCleanupState.Done(filesDeleted = 0, bytesFreed = 0L, filesKept = 0),
        ).inOrder()
    }

    @Test
    fun `a run outside the read-from-audio-files mode is refused`() = runBlocking {
        val kept = cover("cover_aaa.jpg")
        coEvery { trackDao.distinctAlbumArtPaths() } returns emptyList()

        val completed = manager(mode = AlbumCoverStorageMode.PERMANENT).runOnce()

        // Refused, not failed: nothing for the worker to retry, and no
        // rows touched, no files gone, no backfill asked for.
        assertThat(completed).isTrue()
        coVerify(exactly = 0) { trackDao.clearAlbumArtPath(any()) }
        verify(exactly = 0) { backfillScheduler.requestBackfillNow() }
        assertThat(kept.exists()).isTrue()
        // The refusal resets the slate: whatever a stale state said, the
        // screens go back to Idle.
        assertThat(stateStore.recorded).containsExactly(CoverCleanupState.Idle)
        Unit
    }

    @Test
    fun `a stopped worker is rethrown, and the on-disk state stays where the pass stood`() = runBlocking {
        val kept = cover("cover_aaa.jpg")
        coEvery { trackDao.distinctAlbumArtPaths() } returnsMany listOf(
            listOf(kept.absolutePath),
            listOf(kept.absolutePath),
        )
        coEvery { trackDao.clearAlbumArtPath(any()) } throws CancellationException("worker stopped")

        val stopped = runCatching { manager().runOnce() }

        // Cancellation is not failure: it propagates (WorkManager re-runs
        // the job it kept enqueued), and the store deliberately keeps the
        // state the pass had reached — its opening, here — instead of
        // telling the screens the run was never going.
        assertThat(stopped.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        assertThat(stateStore.recorded).containsExactly(
            CoverCleanupState.Running(processed = 0, total = 0),
        )
        assertThat(kept.exists()).isTrue()
    }

    @Test
    fun `a broken pass reports false, so the worker maps it to a retry`() = runBlocking {
        coEvery { trackDao.distinctAlbumArtPaths() } throws IllegalStateException("db gone")

        val completed = manager().runOnce()

        assertThat(completed).isFalse()
        // The failed attempt resets the slate: Running (0 of 0) while the
        // pass tried, Idle once it gave up.
        assertThat(stateStore.recorded).containsExactly(
            CoverCleanupState.Running(processed = 0, total = 0),
            CoverCleanupState.Idle,
        ).inOrder()
    }

    @Test
    fun `a resumed run picks up where the directory stands`() = runBlocking {
        val aaa = cover("cover_aaa.jpg")
        val bbb = cover("cover_bbb.jpg")
        // The process died mid-pass: the rows are already cleared (the
        // re-run's reads see none), the two files are still on disk, and
        // the store still says the run was on its first of two files.
        stateStore.seedOnDisk(CoverCleanupState.Running(processed = 1, total = 2))
        coEvery { trackDao.distinctAlbumArtPaths() } returns emptyList()

        val completed = manager().runOnce()

        assertThat(completed).isTrue()
        assertThat(aaa.exists()).isFalse()
        assertThat(bbb.exists()).isFalse()
        // The re-run reports the totals from where the directory actually
        // stands, overwriting the stale mid-run state with an honest end.
        assertThat(lastDone()).isEqualTo(
            CoverCleanupState.Done(filesDeleted = 2, bytesFreed = 200L, filesKept = 0),
        )
    }

    @Test
    fun `a dead writer's temp leftover goes, a live writer's temp stays`() = runBlocking {
        // Two half-written files named cover_*.tmp, neither a cover any row
        // points at. The STALE one — past DownloadedCoverStore.TMP_AGE_MS —
        // is a dead process's leftover and the run sweeps it with the rest.
        // The YOUNG one may be a save in flight on another thread; deleting
        // it under the writer would fail that save, so it is left for the
        // store's own age-based sweep (audit C1).
        val oldLeftover = File(storeDir.apply { mkdirs() }, DownloadedCoverStore.PREFIX + UUID.randomUUID() + ".tmp")
        oldLeftover.writeBytes(ByteArray(50))
        check(oldLeftover.setLastModified(System.currentTimeMillis() - DownloadedCoverStore.TMP_AGE_MS - 1_000))
        val liveTmp = File(storeDir, DownloadedCoverStore.PREFIX + UUID.randomUUID() + ".tmp")
        liveTmp.writeBytes(ByteArray(70))
        coEvery { trackDao.distinctAlbumArtPaths() } returns emptyList()

        val completed = manager().runOnce()

        assertThat(completed).isTrue()
        assertThat(oldLeftover.exists()).isFalse()
        assertThat(liveTmp.exists()).isTrue()
        val done = lastDone()
        // Only the stale one counted: one file deleted, the live temp not
        // even enumerated.
        assertThat(done.filesDeleted).isEqualTo(1)
        assertThat(done.bytesFreed).isEqualTo(50L)
    }

    @Test
    fun `a delete that fails is counted, not swallowed, and the file stays`() = runBlocking {
        // No row points into the store — the deletes fail on their own: the
        // directory went read-only (a synced or locked folder, a volume the
        // system holds). The run must still finish, still say true, and its
        // ending must say what stayed instead of reporting a clean sweep.
        val first = cover("cover_aaa.jpg")
        val second = cover("cover_bbb.jpg", bytes = 150)
        coEvery { trackDao.distinctAlbumArtPaths() } returnsMany listOf(
            listOf(first.absolutePath, second.absolutePath),
            emptyList(),
        )
        coEvery { trackDao.clearAlbumArtPath(any()) } returns Unit
        check(storeDir.setWritable(false, false)) { "could not make the store read-only" }

        val completed = try {
            manager().runOnce()
        } finally {
            // Give TemporaryFolder's cleanup its write bit back.
            storeDir.setWritable(true, true)
        }

        assertThat(completed).isTrue()
        // Both files are still there — the space was NOT freed — and the
        // rows were still cleared first, so no song points at a missing file.
        assertThat(first.exists()).isTrue()
        assertThat(second.exists()).isTrue()
        val done = lastDone()
        assertThat(done.filesDeleted).isEqualTo(0)
        assertThat(done.filesKept).isEqualTo(2)
        assertThat(done.bytesFreed).isEqualTo(0L)
        // The walk the screens watch still lands: every file processed,
        // the ending honest about what stayed.
        assertThat(stateStore.recorded).containsExactly(
            CoverCleanupState.Running(processed = 0, total = 0),
            CoverCleanupState.Running(processed = 1, total = 2),
            CoverCleanupState.Running(processed = 2, total = 2),
            CoverCleanupState.Done(filesDeleted = 0, bytesFreed = 0L, filesKept = 2),
        ).inOrder()
    }

    @Test
    fun `a reference that lands after the snapshot keeps the file at its delete`() = runBlocking {
        // The bulk reference check is a snapshot. A save that stamps its
        // durable copy after it — a straggling download finishing while the
        // pass runs — must not lose the file to a decision made before the
        // row existed: the per-file re-check (audit C2/F4) sees the new row
        // and keeps the file, and the next run finds it still referenced.
        val late = cover("cover_aaa.jpg")
        coEvery { trackDao.distinctAlbumArtPaths() } returnsMany listOf(
            listOf(late.absolutePath),
            emptyList(),
        )
        coEvery { trackDao.clearAlbumArtPath(any()) } returns Unit
        // The row appears between the snapshot and the per-file re-check.
        coEvery { libraryArtDao.countTracksWithAlbumArtPath(late.absolutePath) } returns 1

        val completed = manager().runOnce()

        assertThat(completed).isTrue()
        assertThat(late.exists()).isTrue()
        val done = lastDone()
        assertThat(done.filesDeleted).isEqualTo(0)
        assertThat(done.filesKept).isEqualTo(1)
        assertThat(done.bytesFreed).isEqualTo(0L)
    }
}

/**
 * The in-memory fake of [CoverCleanupStateStore] the tests run against,
 * recording every transition in order — so a test can assert the walk the
 * screens watch, not only the state the run ends on. [seedOnDisk] stands
 * in for what a killed process left in the DataStore: it sets the backing
 * state without recording it (the run did not write it).
 */
private class RecordingCoverCleanupStateStore : CoverCleanupStateStore {
    private val backing = MutableStateFlow<CoverCleanupState>(CoverCleanupState.Idle)

    /** Every write the run made, in the order it made them. */
    val recorded = mutableListOf<CoverCleanupState>()

    override val state: Flow<CoverCleanupState> = backing

    override suspend fun setRunning(processed: Int, total: Int) {
        CoverCleanupState.Running(processed, total).also {
            backing.value = it
            recorded += it
        }
    }

    override suspend fun setDone(filesDeleted: Int, bytesFreed: Long, filesKept: Int) {
        CoverCleanupState.Done(filesDeleted, bytesFreed, filesKept).also {
            backing.value = it
            recorded += it
        }
    }

    override suspend fun setIdle() {
        CoverCleanupState.Idle.also {
            backing.value = it
            recorded += it
        }
    }

    /** What a killed process left on disk — the resumed run's starting point. */
    fun seedOnDisk(state: CoverCleanupState) {
        backing.value = state
    }
}
