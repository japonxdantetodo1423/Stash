package com.stash.data.download.files

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.LibraryArtDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.prefs.AlbumCoverStoragePreference
import com.stash.core.model.AlbumCoverStorageMode
import com.stash.data.download.backfill.DownloadedArtBackfillScheduler
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The cleanup's deletion safety net, at its hardest edge (#928): the run
 * never deletes a cover a song may still point at — and the case that
 * decides it is the one where the database cannot say what is still in
 * use. The second references read failing (a locked database, a corrupted
 * read) must keep EVERY file, not only the rows whose clear failed: a row
 * written again meanwhile is invisible to those, and deleting its file on
 * their word is the exact lost-cover outcome this pass exists to prevent.
 *
 * These cases live in their own file: the manager's main test file carries
 * the walk-of-the-run coverage, and the v10 build layer patches it — an
 * edit there would break the patch this suite ships under.
 */
class DownloadedCoverCleanupManagerSafetyTest {

    @get:Rule val tmp = TemporaryFolder()

    private val trackDao = mockk<TrackDao>(relaxed = true)
    private val libraryArtDao = mockk<LibraryArtDao>(relaxed = true)
    private val backfillScheduler =
        mockk<DownloadedArtBackfillScheduler>(relaxed = true)
    private val storeDir by lazy { File(tmp.root, DownloadedCoverStore.DIR_NAME) }
    private val stateStore = SafetyRecordingCoverCleanupStateStore()

    private fun manager(): DownloadedCoverCleanupManager {
        val preference = mockk<AlbumCoverStoragePreference>()
        coEvery { preference.current() } returns AlbumCoverStorageMode.ORIGINAL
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

    @Test
    fun `an unverifiable references check keeps every file`() = runBlocking {
        val swept = cover("cover_aaa.jpg")
        val lone = cover("cover_bbb.jpg")
        // The first read sees one row into the store (plus somebody else's
        // addresses) and its clear takes. The second read — the check of
        // what is still referenced — fails outright: the run cannot know
        // what is in use, so nothing may go.
        var reads = 0
        coEvery { trackDao.distinctAlbumArtPaths() } coAnswers {
            reads++
            if (reads == 1) {
                listOf(swept.absolutePath, "embedded:/music/elsewhere.flac")
            } else {
                throw IllegalStateException("db locked")
            }
        }

        val completed = manager().runOnce()

        assertThat(completed).isTrue()
        // Both files are still there: a leftover cover file is harmless, a
        // song pointing at a deleted one is not.
        assertThat(swept.exists()).isTrue()
        assertThat(lone.exists()).isTrue()
        // The ending is honest: nothing freed, everything kept — the user
        // is not told the storage came back.
        val done = stateStore.recorded.last()
        check(done is CoverCleanupState.Done) { "the run ended at $done, not Done" }
        assertThat(done.filesDeleted).isEqualTo(0)
        assertThat(done.bytesFreed).isEqualTo(0L)
        assertThat(done.filesKept).isEqualTo(2)
    }

    @Test
    fun `a failed clear plus a failed check keeps every file, not just the failed rows`() = runBlocking {
        val failedClear = cover("cover_aaa.jpg")
        val clearedFine = cover("cover_bbb.jpg")
        // The first read sees both rows into the store; one clear fails, one
        // takes. The second read fails too — so even the file whose row DID
        // clear keeps its place: the database is unverifiable, and the old
        // fallback kept only failedToClear (cover_aaa) and deleted cover_bbb
        // on the word of a check that never ran.
        var reads = 0
        coEvery { trackDao.distinctAlbumArtPaths() } coAnswers {
            reads++
            if (reads == 1) {
                listOf(failedClear.absolutePath, clearedFine.absolutePath)
            } else {
                throw IllegalStateException("db locked")
            }
        }
        coEvery { trackDao.clearAlbumArtPath(failedClear.absolutePath) } throws IllegalStateException("db locked")
        coEvery { trackDao.clearAlbumArtPath(clearedFine.absolutePath) } returns Unit

        val completed = manager().runOnce()

        assertThat(completed).isTrue()
        assertThat(failedClear.exists()).isTrue()
        assertThat(clearedFine.exists()).isTrue()
        val done = stateStore.recorded.last()
        check(done is CoverCleanupState.Done) { "the run ended at $done, not Done" }
        assertThat(done.filesDeleted).isEqualTo(0)
        assertThat(done.bytesFreed).isEqualTo(0L)
        assertThat(done.filesKept).isEqualTo(2)
    }
}

/**
 * The in-memory fake of [CoverCleanupStateStore] the safety tests run
 * against, recording every transition in order — the same shape the
 * manager's main test file uses, under its own name so the two files can
 * share the package (a top-level `private class` compiles to one JVM
 * class name; two same-named ones in one package is a redeclaration).
 */
private class SafetyRecordingCoverCleanupStateStore : CoverCleanupStateStore {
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
}
