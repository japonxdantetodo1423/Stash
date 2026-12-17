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
 *  - Every row is stamped exactly once — and a row that KEEPS matching
 *    the query after its stamp (the re-checked sentinel re-stamped `""`, a
 *    kept `embedded:` address) is stamped once and walked past, not
 *    re-delivered for ever (audit A1; the keyset cursor makes that
 *    structural — audit F2, 2026-12-10).
 *  - A row whose stamp write fails ends the run with `Result.retry()`:
 *    the loop stops on the row it could not stamp instead of spinning on
 *    it, and the retried run walks from the library's head.
 *  - A copy-writing mode re-checks rows already carrying an `embedded:`
 *    address (the mode-switch re-derivation), and the read-from-audio-files
 *    mode leaves them alone.
 *  - The audit's two remaining walk scenarios (F2, action 2): a mixed
 *    library where half the rows leave the set mid-walk while half stay on
 *    the sentinel, and a row another writer stamps while the walk is still
 *    behind it — the cursor visits every candidate exactly once in both.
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

    private val captured = mutableListOf<Pair<Long, String>>()

    /** A real policy over a stubbed preference, so the mode is the only variable. */
    private fun coverPolicy(mode: AlbumCoverStorageMode): DownloadedCoverPolicy {
        val preference = mockk<AlbumCoverStoragePreference>()
        coEvery { preference.current() } returns mode
        return DownloadedCoverPolicy(preference)
    }

    /** The mode the last backfill ran under: the same one, unless a test says otherwise. */
    private val appliedMode = mutableListOf<AlbumCoverStorageMode?>()

    private fun buildSubject(mode: AlbumCoverStorageMode = AlbumCoverStorageMode.PERMANENT): DownloadedArtBackfillWorker {
        val preference = mockk<AlbumCoverStoragePreference>()
        coEvery { preference.modeChangedSinceApplied() } answers {
            appliedMode.firstOrNull()?.let { it != mode } ?: false
        }
        coEvery { preference.markApplied(any()) } answers { appliedMode.clear(); appliedMode += firstArg<AlbumCoverStorageMode>() }
        return DownloadedArtBackfillWorker(
            appContext = context,
            params = workerParams,
            trackDao = trackDao,
            libraryArtDao = libraryArtDao,
            albumArtCache = albumArtCache,
            pictureReader = pictureReader,
            coverStore = coverStore,
            coverPolicy = coverPolicy(mode),
            preference = preference,
        )
    }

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
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), any(), any()) } returns emptyList()

        val result = buildSubject().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 0) { trackDao.setAlbumArtPath(any(), any()) }
        coVerify(exactly = 0) { pictureReader.read(any()) }
    }

    @Test
    fun `a row with embedded art gets the durable path and the URL rung is skipped`() = runTest {
        val embedded = ByteArray(300) { it.toByte() }
        coEvery { pictureReader.read("/music/1.flac") } returns embedded
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), any(), any()) } returnsMany listOf(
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
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), any(), any()) } returnsMany listOf(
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
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), any(), any()) } returnsMany listOf(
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
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), any(), any()) } returnsMany listOf(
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
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), any(), any()) } returnsMany listOf(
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
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), any(), any()) } returnsMany listOf(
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
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), any(), any()) } returnsMany listOf(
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
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), any(), any()) } returns listOf(stubEntity(id = 20))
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
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), includeEmbedded = true, includeChecked = any()) } returnsMany listOf(
            listOf(stubEntity(id = 5, albumArtPath = "embedded:/music/5.flac")),
            emptyList(),
        )
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), includeEmbedded = false, includeChecked = any()) } returns emptyList()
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
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), includeEmbedded = true, includeChecked = any()) } returns emptyList()
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), includeEmbedded = false, includeChecked = any()) } returns emptyList()
        setUpCapture()

        val result = buildSubject(mode = AlbumCoverStorageMode.COMBINED).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 0) { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), includeEmbedded = true, includeChecked = any()) }
    }

    @Test
    fun `a mode switch asks for the rows stamped with the checked-and-none sentinel`() = runTest {
        // The sentinel means "no cover found under the mode that was in
        // force": after a switch those rows are worth another look, or a
        // song with no cover under one mode keeps none under the next.
        appliedMode += AlbumCoverStorageMode.ORIGINAL
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), any(), any()) } returns emptyList()

        val result = buildSubject(mode = AlbumCoverStorageMode.COMBINED).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), any(), includeChecked = true) }
    }

    @Test
    fun `a whole library of re-checked sentinel rows is visited, not just the first page`() = runTest {
        // The audit-A1 starvation case, played against a faithful fake of
        // the candidate query: every row re-stamps "" (no art anywhere), so
        // every row KEEPS matching the includeChecked selection — exactly
        // the rows an OFFSET walk re-delivered page after page while its
        // seen-filter drained them (audit A1), and the case a shrinking
        // set made worse for the offset advance (audit F2, 2026-12-10).
        // The cursor walk must visit the whole library anyway.
        appliedMode += AlbumCoverStorageMode.ORIGINAL
        coEvery { pictureReader.read(any()) } returns null
        val rows = (1L..120L).map { stubEntity(id = it) }
        // The fake tracks every stamp the way the query's own WHERE does: a
        // real address leaves the candidate set, the "" sentinel stays in
        // it, an unstamped row is still NULL and matches too.
        val stamped = mutableMapOf<Long, String>()
        coEvery { trackDao.setAlbumArtPath(any(), any()) } coAnswers {
            captured += firstArg<Long>() to secondArg<String>()
            stamped[firstArg()] = secondArg()
        }
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), any(), any()) } coAnswers {
            val afterId = firstArg<Long>()
            val limit = secondArg<Int>()
            rows.filter { (stamped[it.id] ?: "") == "" && it.id > afterId }.take(limit)
        }

        val result = buildSubject(mode = AlbumCoverStorageMode.COMBINED).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertThat(captured.map { it.first }).isEqualTo((1L..120L).toList())
    }

    @Test
    fun `a re-derivation that fails keeps the row's working embedded address`() = runTest {
        // A mode switch to permanent re-selects the "embedded:" rows. When
        // the re-derivation fails on both rungs (the file unreadable right
        // now, no network), the row must keep the address that still draws —
        // stamping the checked-and-none sentinel would park it coverless
        // until the next release (audit A5).
        appliedMode += AlbumCoverStorageMode.ORIGINAL
        coEvery { pictureReader.read(any()) } returns null
        coEvery { albumArtCache.resolveArt(any()) } returns null
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), any(), any()) } returnsMany listOf(
            listOf(stubEntity(id = 9, albumArtUrl = "https://i.scdn.co/image/9", albumArtPath = "embedded:/music/9.flac")),
            emptyList(),
        )
        setUpCapture()

        val result = buildSubject(mode = AlbumCoverStorageMode.PERMANENT).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertThat(captured).containsExactly(9L to "embedded:/music/9.flac")
    }

    @Test
    fun `a mixed library of rows that leave and sentinels that stay is fully visited`() = runTest {
        // The audit-F2 mixed composition (2026-12-10, action 2): as rows
        // stamp real addresses they LEAVE the candidate set and everything
        // behind them shifts forward — exactly what broke the OFFSET
        // advance. Half this library leaves mid-walk, half stays on the
        // sentinel; the cursor must visit every candidate exactly once, in
        // id order, skipping nothing the shifting set moved and
        // re-delivering nothing.
        appliedMode += AlbumCoverStorageMode.ORIGINAL
        coEvery { pictureReader.read(any()) } returns null
        val artFile = File(tmp.root, "cache-art.jpg").apply { writeBytes(ByteArray(128) { 9 }) }
        coEvery { albumArtCache.resolveArt(any()) } returns artFile
        every { albumArtCache.persistArtFile(artFile) } returns "/files/downloaded_art/cover_evens.jpg"
        val rows = (1L..120L).map {
            // Even ids carry a URL that resolves: they stamp a real address
            // and leave the set. Odd ids have nothing: they re-stamp the
            // "" sentinel and stay.
            stubEntity(id = it, albumArtUrl = if (it % 2 == 0L) "https://i.scdn.co/image/$it" else null)
        }
        val stamped = mutableMapOf<Long, String>()
        coEvery { trackDao.setAlbumArtPath(any(), any()) } coAnswers {
            captured += firstArg<Long>() to secondArg<String>()
            stamped[firstArg()] = secondArg()
        }
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), any(), any()) } coAnswers {
            val afterId = firstArg<Long>()
            val limit = secondArg<Int>()
            rows.filter {
                val stamp = stamped[it.id]
                // Unstamped (NULL) and sentinel ("" re-stamped) rows keep
                // matching; a real address took the row out of the set.
                (stamp == null || stamp == "") && it.id > afterId
            }.take(limit)
        }

        val result = buildSubject(mode = AlbumCoverStorageMode.COMBINED).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertThat(captured.map { it.first }).isEqualTo((1L..120L).toList())
        // Every odd row sits on the sentinel, every even row on its copy.
        assertThat(captured.count { it.second == "" }).isEqualTo(60)
        assertThat(captured.count { it.second == "/files/downloaded_art/cover_evens.jpg" }).isEqualTo(60)
    }

    @Test
    fun `a row stamped by another writer mid-walk simply leaves the walk's path`() = runTest {
        // The audit-F2 concurrent-mutation scenario (2026-12-10, action 2):
        // while the pass runs, another writer stamps a real address on a row
        // the cursor has not reached yet. The row leaves the candidate set
        // before the walk gets there — the cursor must neither skip its
        // neighbours (the set shifted under it again) nor re-deliver the
        // stamped row, and the run still ends having visited every
        // remaining candidate.
        appliedMode += AlbumCoverStorageMode.ORIGINAL
        coEvery { pictureReader.read(any()) } returns null
        val rows = (1L..120L).map { stubEntity(id = it) }
        val stamped = mutableMapOf<Long, String>()
        coEvery { trackDao.setAlbumArtPath(any(), any()) } coAnswers {
            captured += firstArg<Long>() to secondArg<String>()
            stamped[firstArg()] = secondArg()
        }
        coEvery { libraryArtDao.getTracksNeedingDownloadedArtAfter(any(), any(), any(), any()) } coAnswers {
            val afterId = firstArg<Long>()
            val limit = secondArg<Int>()
            // The foreign writer's stamp lands once the first page has been
            // drained: row 80 — ahead of the cursor — suddenly carries a
            // real address of its own.
            if (afterId == 50L && !stamped.containsKey(80L)) stamped[80L] = "/files/downloaded_art/foreign.jpg"
            rows.filter {
                val stamp = stamped[it.id]
                (stamp == null || stamp == "") && it.id > afterId
            }.take(limit)
        }

        val result = buildSubject(mode = AlbumCoverStorageMode.COMBINED).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        // Row 80 was never the walk's to stamp; every other candidate was.
        assertThat(captured.map { it.first }).isEqualTo((1L..120L).toList() - 80L)
        coVerify(exactly = 0) { trackDao.setAlbumArtPath(80L, any()) }
    }
}
