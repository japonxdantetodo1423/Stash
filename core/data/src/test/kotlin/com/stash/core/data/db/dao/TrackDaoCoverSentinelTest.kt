package com.stash.core.data.db.dao

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.TrackEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The `album_art_path` conventions the offline-cover work runs on (#928):
 * NULL is "needs deriving", a real path is a durable copy, an
 * `embedded:` address is the audio file's own picture, and `""` is the
 * backfill's checked-and-none sentinel — "no cover found under the mode
 * that was in force", not "no cover, ever".
 *
 * Under test, against a real Room database: the sweep's query keeps the
 * sentinel out until a mode switch asks for the checked rows again (the
 * error-2 fix — a song that had no cover under one mode must not keep none
 * under the next); the count Library Health's "Download missing covers" row
 * reads; the display fallback's URL lookup; and the per-row clear that
 * un-stamps an address whose file went away with its reason.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class TrackDaoCoverSentinelTest {

    private lateinit var db: StashDatabase
    private lateinit var dao: TrackDao

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            StashDatabase::class.java,
        ).allowMainThreadQueries().build()
        dao = db.trackDao()
    }

    @After fun tearDown() = db.close()

    private fun row(id: Long, albumArtPath: String?, albumArtUrl: String? = null) = TrackEntity(
        id = id,
        title = "T$id",
        artist = "A$id",
        durationMs = 0L,
        isDownloaded = true,
        filePath = "/music/$id.flac",
        isStreamable = false,
        albumArtUrl = albumArtUrl,
        albumArtPath = albumArtPath,
    )

    @Test fun `the checked-and-none sentinel keeps a row out of the sweep`() = runTest {
        dao.insert(row(1L, albumArtPath = ""))
        dao.insert(row(2L, albumArtPath = null))

        val sweep = dao.getTracksNeedingDownloadedArt(
            limit = 10, offset = 0, includeEmbedded = false, includeChecked = false,
        )

        // The NULL row is swept; the sentinel row is not — it was checked.
        assertEquals(listOf(2L), sweep.map { it.id })
    }

    @Test fun `a mode switch asks for the checked rows again`() = runTest {
        dao.insert(row(1L, albumArtPath = ""))

        val sweep = dao.getTracksNeedingDownloadedArt(
            limit = 10, offset = 0, includeEmbedded = false, includeChecked = true,
        )

        assertEquals(listOf(1L), sweep.map { it.id })
    }

    @Test fun `durable addresses never re-enter, embedded ones only for a copy-writing mode`() = runTest {
        dao.insert(row(1L, albumArtPath = "/data/downloaded_art/cover_abc.jpg"))
        dao.insert(row(2L, albumArtPath = "embedded:/music/1.flac"))
        dao.insert(row(3L, albumArtPath = null))

        val withoutEmbedded = dao.getTracksNeedingDownloadedArt(
            limit = 10, offset = 0, includeEmbedded = false, includeChecked = false,
        )
        val forCopyMode = dao.getTracksNeedingDownloadedArt(
            limit = 10, offset = 0, includeEmbedded = true, includeChecked = false,
        )

        // A durable copy is already the shape every mode wants; an
        // "embedded:" row re-enters only when the mode in force writes
        // copies and must re-derive it.
        assertEquals(listOf(3L), withoutEmbedded.map { it.id })
        assertEquals(listOf(2L, 3L), forCopyMode.map { it.id })
    }

    @Test fun `the missing-covers count is the rows without a working address`() = runTest {
        dao.insert(row(1L, albumArtPath = null))
        dao.insert(row(2L, albumArtPath = ""))
        dao.insert(row(3L, albumArtPath = "/data/downloaded_art/cover_abc.jpg"))
        dao.insert(row(4L, albumArtPath = "embedded:/music/4.flac"))
        dao.insert(row(5L, albumArtPath = null).copy(isDownloaded = false))

        // NULL and the sentinel count — the sweep drains exactly them.
        // A durable copy, an embedded picture, and a row that is not a
        // download any more do not.
        assertEquals(2, dao.countTracksMissingCoverAddress())
    }

    @Test fun `the fallback answers the row's remote URL, and null without one`() = runTest {
        dao.insert(row(1L, albumArtPath = "embedded:/music/1.flac", albumArtUrl = "https://i.scdn.co/image/1.jpg"))
        dao.insert(row(2L, albumArtPath = "embedded:/music/2.flac"))

        assertEquals(
            "https://i.scdn.co/image/1.jpg",
            dao.remoteArtUrlForAlbumArtPath("embedded:/music/1.flac"),
        )
        assertNull(dao.remoteArtUrlForAlbumArtPath("embedded:/music/2.flac"))
        // An address no row carries answers null, not another row's URL.
        assertNull(dao.remoteArtUrlForAlbumArtPath("embedded:/music/gone.flac"))
    }

    @Test fun `clearing a row's address puts it back in the sweep`() = runTest {
        dao.insert(row(1L, albumArtPath = "embedded:/music/1.flac"))
        assertEquals(0, dao.countTracksMissingCoverAddress())

        dao.clearAlbumArtPathForTrack(1L)

        val cleared = dao.getById(1L)
        assertTrue(cleared != null)
        assertNull(cleared?.albumArtPath)
        assertEquals(1, dao.countTracksMissingCoverAddress())
        val sweep = dao.getTracksNeedingDownloadedArt(
            limit = 10, offset = 0, includeEmbedded = false, includeChecked = false,
        )
        assertFalse(sweep.none { it.id == 1L })
    }
}
