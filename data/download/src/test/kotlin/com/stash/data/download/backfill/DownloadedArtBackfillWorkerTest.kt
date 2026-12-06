package com.stash.data.download.backfill

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.LibraryArtDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.prefs.AlbumCoverStoragePreference
import com.stash.core.model.AlbumCoverStorageMode
import com.stash.data.download.files.AlbumArtCache
import com.stash.data.download.files.DownloadedCoverPolicy
import com.stash.data.download.files.DownloadedCoverStore
import com.stash.data.download.files.EmbeddedPictureReader
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Unit tests for [DownloadedArtBackfillWorker].
 *
 * Instantiated directly with mocked assisted params, as
 * [MetadataBackfillWorkerTest] does — no Hilt graph needed.
 *
 * Behaviour under test:
 *  - An empty candidate set short-circuits to `Result.success()` with no
 *    writes at all.
 *  - A row whose file carries an embedded picture gets the address its
 *    storage mode records — the store's path in the permanent mode, an
 *    `embedded:` address in the read-from-audio-files and combined modes
 *    (no file written) — and the URL rung is never reached for it.
 *  - The read-from-audio-files mode skips the URL rung entirely: nothing
 *    it resolves would be written, so a row with no embedded picture gets
 *    the `""` checked-and-none sentinel without a fetch.
 *  - A row with no embedded picture and a usable URL gets the store path
 *    resolved through [AlbumArtCache] (the copy-writing modes).
 *  - Every row is stamped exactly once — the self-draining shape mirrors
 *    [MetadataBackfillWorker]'s.
 *  - A row whose stamp write fails ends the run with `Result.retry()`:
 *    the loop never re-selects an unstamped row forever (the offset-0
 *    query would return it on every pass otherwise).
 *  - A copy-writing mode re-checks rows already carrying an `embedded:`
 *    address (the mode-switch re-derivation), and the read-from-audio-files
 *    mode leaves them alone.
 *  - The sweep's walk lands in the state store at every step (the opening
 *    at the snapshot total, one step per row, the honest ending), and a
 *    run that ends in retry resets the slate to Idle.
 */
class DownloadedArtBackfillWorkerTest {

    @get:Rule val tmp = TemporaryFolder()

    private val context: Context = mockk(relaxed = true)
    private val workerParams: WorkerParameters = mockk(relaxed = true)
    private val trackDao: TrackDao = mockk(relaxed = true)
    private val libraryArtDao: LibraryArtDao = mockk(relaxed = true)
    private val albumArtCache: AlbumArtCache = mockk(relaxed = true)
    private val pictureReader: EmbeddedPictureReader = mockk(relaxed = true)
    private val coverStore by lazy { DownloadedCoverStore(File(tmp.root, "downloaded_art")) }
    private val stateStore = RecordingBackfillStateStore()

    private val captured = mutableListOf<Pair<Long, String>>()

    /** A real policy over a stubbed preference, so the mode is the only variable. */
    private fun coverPolicy(mode: AlbumCoverStorageMode): DownloadedCoverPolicy {
        val preference = mockk<AlbumCoverStoragePreference>()
        coEvery { preference.current() } returns mode
        return DownloadedCoverPolicy(preference)
    }

    private fun buildSubject(mode: AlbumCoverStorageMode = AlbumCoverStorageMode.PERMANENT): DownloadedArtBackfillWorker =
        DownloadedArtBackfillWorker(
            appContext = context,
            params = workerParams,
            trackDao = trackDao,
            libraryArtDao = libraryArtDao,
            albumArtCache = albumArtCache,
            pictureReader = pictureReader,
            coverStore = coverStore,
            coverPolicy = coverPolicy(mode),
            stateStore = stateStore,
        )

    private fun stubEntity(
        id: Long,
        filePath: String? = "/music/$id.flac",
        albumArtUrl: String? = null,
        albumArtPath: String? = null,
    ) = TrackEntity(
        id = id,
        title = "Track $id",
        artist = "Artist $id",
        album = "Album $id",
        filePath = filePath,
        isDownloaded = true,
        albumArtUrl = albumArtUrl,
        albumArtPath = albumArtPath,
    )

    private fun setUpCapture() {
        coEvery { trackDao.setAlbumArtPath(any(), any()) } answers {
            captured += firstArg<Long>() to secondArg()
            Unit
        }
    }

    @Test
    fun `empty library returns success without touching any row`() = runTest {
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returns emptyList()

        val result = buildSubject().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 0) { trackDao.setAlbumArtPath(any(), any()) }
        coVerify(exactly = 0) { pictureReader.read(any()) }
    }

    @Test
    fun `a row with embedded art gets the durable path and the URL rung is skipped`() = runTest {
        val embedded = ByteArray(300) { it.toByte() }
        coEvery { pictureReader.read("/music/1.flac") } returns embedded
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returnsMany listOf(
            listOf(stubEntity(id = 1)),
            emptyList(),
        )
        setUpCapture()

        val result = buildSubject(mode = AlbumCoverStorageMode.PERMANENT).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertThat(captured).containsExactly(1L to coverStore.save(embedded)!!)
        // The remote rung costs a network fetch — never paid when the file
        // already carried the cover.
        coVerify(exactly = 0) { albumArtCache.resolveArt(any()) }
    }

    @Test
    fun `read-from-audio-files addresses the row's own file and writes no copy`() = runTest {
        val embedded = ByteArray(300) { it.toByte() }
        coEvery { pictureReader.read("/music/1.flac") } returns embedded
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returnsMany listOf(
            listOf(stubEntity(id = 1)),
            emptyList(),
        )
        setUpCapture()

        val result = buildSubject(mode = AlbumCoverStorageMode.ORIGINAL).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertThat(captured).containsExactly(1L to "embedded:/music/1.flac")
        // Nothing was written to the durable store for this row.
        assertThat(coverStore.dir.listFiles().orEmpty().filter { it.name.startsWith(DownloadedCoverStore.PREFIX) }).isEmpty()
    }

    @Test
    fun `combined addresses the row's own file too, and keeps the URL rung for files without a picture`() = runTest {
        val embedded = ByteArray(64) { 1 }
        coEvery { pictureReader.read("/music/10.flac") } returns embedded
        coEvery { pictureReader.read("/music/11.flac") } returns null
        val artFile = File(tmp.root, "cache-art.jpg").apply { writeBytes(ByteArray(128) { 9 }) }
        coEvery { albumArtCache.resolveArt(any()) } returns artFile
        every { albumArtCache.persistArtFile(artFile) } returns "/files/downloaded_art/cover_abc.jpg"
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returnsMany listOf(
            listOf(stubEntity(id = 10), stubEntity(id = 11, albumArtUrl = "https://i.scdn.co/image/abc")),
            emptyList(),
        )
        setUpCapture()

        val result = buildSubject(mode = AlbumCoverStorageMode.COMBINED).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertThat(captured).containsExactly(
            10L to "embedded:/music/10.flac",
            11L to "/files/downloaded_art/cover_abc.jpg",
        ).inOrder()
    }

    @Test
    fun `read-from-audio-files skips the URL rung entirely`() = runTest {
        coEvery { pictureReader.read("/music/2.flac") } returns null
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returnsMany listOf(
            listOf(stubEntity(id = 2, albumArtUrl = "https://i.scdn.co/image/abc")),
            emptyList(),
        )
        setUpCapture()

        val result = buildSubject(mode = AlbumCoverStorageMode.ORIGINAL).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        // "" leaves the candidate query's IS NULL set, terminating the sweep;
        // the next version's run retries the row wholesale. No fetch was
        // paid: nothing the URL rung resolves would be written in this mode.
        assertThat(captured).containsExactly(2L to "")
        coVerify(exactly = 0) { albumArtCache.resolveArt(any()) }
    }

    @Test
    fun `a row with nothing embedded and no URL gets the checked-and-none sentinel`() = runTest {
        coEvery { pictureReader.read("/music/2.flac") } returns null
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returnsMany listOf(
            listOf(stubEntity(id = 2)),
            emptyList(),
        )
        setUpCapture()

        val result = buildSubject().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertThat(captured).containsExactly(2L to "")
    }

    @Test
    fun `a row without embedded art falls back to its album art URL`() = runTest {
        val artFile = File(tmp.root, "cache-art.jpg").apply { writeBytes(ByteArray(128) { 9 }) }
        val entity = stubEntity(id = 3, albumArtUrl = "https://i.scdn.co/image/abc")
        coEvery { pictureReader.read("/music/3.flac") } returns null
        coEvery { albumArtCache.resolveArt(any()) } returns artFile
        every { albumArtCache.persistArtFile(artFile) } returns "/files/downloaded_art/cover_abc.jpg"
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returnsMany listOf(
            listOf(entity),
            emptyList(),
        )
        setUpCapture()

        val result = buildSubject().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertThat(captured).containsExactly(3L to "/files/downloaded_art/cover_abc.jpg")
    }

    @Test
    fun `every row is stamped exactly once, however it ends`() = runTest {
        val embedded = ByteArray(64) { 1 }
        coEvery { pictureReader.read(any()) } returnsMany listOf(embedded, null, embedded)
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returnsMany listOf(
            listOf(
                stubEntity(id = 10),
                stubEntity(id = 11),
                stubEntity(id = 12, albumArtUrl = "https://art/12"),
            ),
            emptyList(),
        )
        coEvery { albumArtCache.resolveArt(any()) } returns null
        setUpCapture()

        buildSubject().doWork()

        assertThat(captured.map { it.first }).containsExactly(10L, 11L, 12L).inOrder()
        coVerify(exactly = 3) { trackDao.setAlbumArtPath(any(), any()) }
    }

    @Test
    fun `a failed stamp write ends the run with retry instead of looping forever`() = runTest {
        // The row never leaves the candidate set: its stamp write fails.
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returns listOf(stubEntity(id = 20))
        coEvery { pictureReader.read(any()) } returns null
        coEvery { trackDao.setAlbumArtPath(any(), any()) } throws RuntimeException("disk full")

        val result = buildSubject().doWork()

        assertEquals(ListenableWorker.Result.retry(), result)
        // Exactly one attempt per run — the failure stops the loop; WorkManager's
        // backoff, not this while(true), spaces the next try.
        coVerify(exactly = 1) { trackDao.setAlbumArtPath(any(), any()) }
    }

    @Test
    fun `a copy-writing mode re-checks rows already carrying an embedded address`() = runTest {
        val embedded = ByteArray(32) { 2 }
        coEvery { pictureReader.read("/music/5.flac") } returns embedded
        // The permanent mode's query includes the embedded: rows...
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), includeEmbedded = true) } returnsMany listOf(
            listOf(stubEntity(id = 5, albumArtPath = "embedded:/music/5.flac")),
            emptyList(),
        )
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), includeEmbedded = false) } returns emptyList()
        setUpCapture()

        val result = buildSubject(mode = AlbumCoverStorageMode.PERMANENT).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        // ...and re-derives the row under the copy-writing rule.
        assertThat(captured).containsExactly(5L to coverStore.save(embedded)!!)
    }

    @Test
    fun `the combined mode does not re-check the rows that already carry an embedded address`() = runTest {
        // The combined mode derives an "embedded:" address for a file that
        // carries its own picture — the very condition that query selects
        // on. Re-deriving those rows would hand the same row back for
        // ever, so the mode must not ask for them.
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), includeEmbedded = true) } returns emptyList()
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), includeEmbedded = false) } returns emptyList()
        setUpCapture()

        val result = buildSubject(mode = AlbumCoverStorageMode.COMBINED).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 0) { trackDao.getTracksNeedingDownloadedArt(any(), any(), includeEmbedded = true) }
    }

    @Test
    fun `a row that stays in the result set is stamped once and the sweep still ends`() = runTest {
        // A stamp that does not take the row out of the query (a write that
        // silently did nothing) must not spin the sweep for ever.
        coEvery { pictureReader.read("/music/7.flac") } returns ByteArray(16) { 3 }
        val row = stubEntity(id = 7)
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returnsMany listOf(
            listOf(row),
            listOf(row),
            listOf(row),
        )
        setUpCapture()

        val result = buildSubject(mode = AlbumCoverStorageMode.PERMANENT).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertThat(captured.map { it.first }).containsExactly(7L)
    }

    @Test
    fun `the sweep's walk lands in the state store at every step`() = runTest {
        // One row leaves with a cover (its file's own picture), one with the
        // checked-and-none sentinel: the walk Library Health's "Missing
        // album covers" row shows opens at the snapshot total, steps once
        // per row, and ends on the honest split.
        coEvery { libraryArtDao.countTracksNeedingDownloadedArt(any()) } returns 2
        coEvery { pictureReader.read("/music/30.flac") } returns ByteArray(64) { 1 }
        coEvery { pictureReader.read("/music/31.flac") } returns null
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returnsMany listOf(
            listOf(stubEntity(id = 30), stubEntity(id = 31)),
            emptyList(),
        )
        setUpCapture()

        val result = buildSubject(mode = AlbumCoverStorageMode.ORIGINAL).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertThat(stateStore.recorded).containsExactly(
            DownloadedArtBackfillState.Running(processed = 0, total = 2),
            DownloadedArtBackfillState.Running(processed = 1, total = 2),
            DownloadedArtBackfillState.Running(processed = 2, total = 2),
            DownloadedArtBackfillState.Done(addressed = 1, stillMissing = 1),
        ).inOrder()
    }

    @Test
    fun `a failed stamp write resets the slate to Idle between attempts`() = runTest {
        // The run ends in retry, not success: between WorkManager's attempts
        // the sweep is not running, and the row says so instead of freezing
        // on a number.
        coEvery { libraryArtDao.countTracksNeedingDownloadedArt(any()) } returns 1
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returns listOf(stubEntity(id = 40))
        coEvery { pictureReader.read(any()) } returns null
        coEvery { trackDao.setAlbumArtPath(any(), any()) } throws RuntimeException("disk full")

        val result = buildSubject(mode = AlbumCoverStorageMode.ORIGINAL).doWork()

        assertEquals(ListenableWorker.Result.retry(), result)
        assertThat(stateStore.recorded).containsExactly(
            DownloadedArtBackfillState.Running(processed = 0, total = 1),
            DownloadedArtBackfillState.Idle,
        ).inOrder()
    }
}

/**
 * The in-memory fake of [DownloadedArtBackfillStateStore] the worker tests run
 * against, recording every transition in order — the walk Library Health's
 * "Missing album covers" row shows. A DataStore wants a real Context; the
 * interface exists so the tests don't need one.
 */
private class RecordingBackfillStateStore : DownloadedArtBackfillStateStore {
    private val backing = MutableStateFlow<DownloadedArtBackfillState>(DownloadedArtBackfillState.Idle)

    /** Every write the sweep made, in the order it made them. */
    val recorded = mutableListOf<DownloadedArtBackfillState>()

    override val state: Flow<DownloadedArtBackfillState> = backing

    override suspend fun setRunning(processed: Int, total: Int) {
        DownloadedArtBackfillState.Running(processed, total).also {
            backing.value = it
            recorded += it
        }
    }

    override suspend fun setDone(addressed: Int, stillMissing: Int) {
        DownloadedArtBackfillState.Done(addressed, stillMissing).also {
            backing.value = it
            recorded += it
        }
    }

    override suspend fun setIdle() {
        DownloadedArtBackfillState.Idle.also {
            backing.value = it
            recorded += it
        }
    }
}
