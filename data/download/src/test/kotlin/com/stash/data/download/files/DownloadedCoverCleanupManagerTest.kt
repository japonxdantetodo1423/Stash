package com.stash.data.download.files

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.prefs.AlbumCoverStoragePreference
import com.stash.core.model.AlbumCoverStorageMode
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Library Health's Cleanup (#928 storage modes): the run that clears every
 * row pointing into the durable cover store, then deletes the store's
 * files — offered only while covers are read from the audio files.
 *
 * Under test: the rows are cleared before their files go (and only the
 * durable ones — an "embedded:" address or a remote URL is somebody
 * else's), the totals count unique files, a run outside the
 * read-from-audio-files mode is refused — and the integrity rules a failed
 * run must keep: a path whose clear failed keeps its file, a delete that
 * fails is counted rather than swallowed, a broken database deletes
 * nothing, and a run the process died inside is resumed on the next start.
 * The manager runs on its own app-lifetime scope, so the tests await its
 * [CoverCleanupState] like the screens do (runBlocking + a timeout, as
 * LocalImportCoordinator's extension test awaits its state).
 */
class DownloadedCoverCleanupManagerTest {

    @get:Rule val tmp = TemporaryFolder()

    private val trackDao = mockk<TrackDao>(relaxed = true)
    private val backfillScheduler = mockk<com.stash.data.download.backfill.DownloadedArtBackfillScheduler>(relaxed = true)
    private val storeDir = File(tmp.root, "downloaded_art")

    private fun manager(mode: AlbumCoverStorageMode = AlbumCoverStorageMode.ORIGINAL): DownloadedCoverCleanupManager {
        val preference = mockk<AlbumCoverStoragePreference>()
        coEvery { preference.current() } returns mode
        return DownloadedCoverCleanupManager(trackDao, DownloadedCoverStore(storeDir), preference, backfillScheduler)
    }

    private fun cover(name: String, bytes: Int = 100): File {
        storeDir.mkdirs()
        return File(storeDir, name).apply { writeBytes(ByteArray(bytes) { name.hashCode().toByte() }) }
    }

    /** The durable marker an interrupted run leaves behind (the manager writes it beside the store). */
    private fun pendingMarker(): File = File(tmp.root, DownloadedCoverCleanupManager.PENDING_MARKER_NAME)

    @Test
    fun `rows into the store are cleared, other addresses are not, and the files go`() = runBlocking {
        val shared = cover("cover_aaa.jpg")
        val lone = cover("cover_bbb.jpg")
        val cleared = slot<String>()
        coEvery { trackDao.distinctAlbumArtPaths() } returns listOf(
            shared.absolutePath,
            "embedded:/music/elsewhere.flac",
            "https://i.scdn.co/image/remote.jpg",
        )
        coEvery { trackDao.clearAlbumArtPath(capture(cleared)) } returns Unit

        val subject = manager()
        subject.start()
        val done = withTimeout(10_000) { subject.state.first { it is CoverCleanupState.Done } } as CoverCleanupState.Done

        // Only the durable store's path was cleared — one clear for the
        // album's shared file, whatever many rows recorded it.
        assertThat(cleared.captured).isEqualTo(shared.absolutePath)
        assertThat(shared.exists()).isFalse()
        assertThat(lone.exists()).isFalse()
        assertThat(done.filesDeleted).isEqualTo(2)
        assertThat(done.bytesFreed).isEqualTo(200L)
        assertThat(done.filesRemaining).isEqualTo(0)
        assertThat(pendingMarker().exists()).isFalse()
    }

    @Test
    fun `an empty store finishes with nothing deleted`() = runBlocking {
        storeDir.mkdirs()
        coEvery { trackDao.distinctAlbumArtPaths() } returns emptyList()

        val subject = manager()
        subject.start()
        val done = withTimeout(10_000) { subject.state.first { it is CoverCleanupState.Done } } as CoverCleanupState.Done

        assertThat(done.filesDeleted).isEqualTo(0)
        assertThat(done.bytesFreed).isEqualTo(0L)
        assertThat(done.filesRemaining).isEqualTo(0)
    }

    @Test
    fun `a run outside the read-from-audio-files mode is refused`() = runBlocking {
        cover("cover_aaa.jpg")
        coEvery { trackDao.distinctAlbumArtPaths() } returns emptyList()

        val subject = manager(mode = AlbumCoverStorageMode.PERMANENT)
        subject.start()
        // No state transition happens: refused runs stay idle, and the
        // store's files stay too.
        val state = withTimeout(1_000) { subject.state.first { it !is CoverCleanupState.Running } }
        assertThat(state).isEqualTo(CoverCleanupState.Idle)
        assertThat(File(storeDir, "cover_aaa.jpg").exists()).isTrue()
    }

    @Test
    fun `a second start while running is a no-op`() = runBlocking {
        cover("cover_aaa.jpg")
        coEvery { trackDao.distinctAlbumArtPaths() } returns emptyList()

        val subject = manager()
        subject.start()
        subject.start() // must not throw or double-run
        withTimeout(10_000) { subject.state.first { it is CoverCleanupState.Done } }
    }

    @Test
    fun `a path whose clear failed keeps its file — the row still uses it`() = runBlocking {
        val kept = cover("cover_keep.jpg")
        val gone = cover("cover_gone.jpg") // an orphan: no row points at it
        coEvery { trackDao.distinctAlbumArtPaths() } returns listOf(kept.absolutePath)
        coEvery { trackDao.clearAlbumArtPath(kept.absolutePath) } throws RuntimeException("database is locked")

        val subject = manager()
        subject.start()
        val done = withTimeout(10_000) { subject.state.first { it is CoverCleanupState.Done } } as CoverCleanupState.Done

        // The uncleared path's file stays: a row still recording the address
        // means the file it names is still in use. The orphan goes.
        assertThat(kept.exists()).isTrue()
        assertThat(gone.exists()).isFalse()
        assertThat(done.filesDeleted).isEqualTo(1)
        assertThat(done.filesRemaining).isEqualTo(1)
    }

    @Test
    fun `a delete that fails is counted, not swallowed`() = runBlocking {
        val a = cover("cover_aaa.jpg")
        val b = cover("cover_bbb.jpg")
        coEvery { trackDao.distinctAlbumArtPaths() } returns emptyList()
        // POSIX: unlink needs write access to the directory, so a read-only
        // store makes every delete fail while the files stay listable.
        assertThat(storeDir.setWritable(false)).isTrue()
        try {
            val subject = manager()
            subject.start()
            val done = withTimeout(10_000) { subject.state.first { it is CoverCleanupState.Done } } as CoverCleanupState.Done

            assertThat(a.exists()).isTrue()
            assertThat(b.exists()).isTrue()
            assertThat(done.filesDeleted).isEqualTo(0)
            assertThat(done.filesRemaining).isEqualTo(2)
        } finally {
            storeDir.setWritable(true)
        }
    }

    @Test
    fun `a broken database deletes nothing`() = runBlocking {
        cover("cover_aaa.jpg")
        coEvery { trackDao.distinctAlbumArtPaths() } throws RuntimeException("database is broken")

        val subject = manager()
        subject.start()
        // The failed run is awaited the only honest way: the DAO was asked,
        // and then the run settles without ever deleting anything.
        coVerify(timeout = 10_000) { trackDao.distinctAlbumArtPaths() }
        while (subject.state.value is CoverCleanupState.Running) delay(50)
        assertThat(subject.state.value).isEqualTo(CoverCleanupState.Idle)
        assertThat(File(storeDir, "cover_aaa.jpg").exists()).isTrue()
        // The marker stays: the next app start resumes the sweep.
        assertThat(pendingMarker().exists()).isTrue()
    }

    @Test
    fun `a run interrupted by process death resumes on the next start`() = runBlocking {
        val leftover = cover("cover_aaa.jpg")
        coEvery { trackDao.distinctAlbumArtPaths() } returns emptyList()
        // What a dead process leaves behind: rows maybe cleared, files maybe
        // gone, the pending marker still there.
        assertThat(pendingMarker().createNewFile()).isTrue()

        val subject = manager()
        subject.resumeIfNeeded()
        val done = withTimeout(10_000) { subject.state.first { it is CoverCleanupState.Done } } as CoverCleanupState.Done

        assertThat(leftover.exists()).isFalse()
        assertThat(done.filesDeleted).isEqualTo(1)
        assertThat(pendingMarker().exists()).isFalse()
    }

    @Test
    fun `resumeIfNeeded without a marker is a no-op`() = runBlocking {
        cover("cover_aaa.jpg")
        coEvery { trackDao.distinctAlbumArtPaths() } returns emptyList()

        val subject = manager()
        subject.resumeIfNeeded()
        // No run started: nothing was asked of the DAO, the file stays.
        delay(250)
        coVerify(exactly = 0) { trackDao.distinctAlbumArtPaths() }
        assertThat(File(storeDir, "cover_aaa.jpg").exists()).isTrue()
    }
}
