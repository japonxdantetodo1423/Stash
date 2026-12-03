package com.stash.core.data.db.dao

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.TrackEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The `""` checked-and-none sentinel and its reset (#928): the sweep's
 * selection (`TrackDao.getTracksNeedingDownloadedArt`) leaves the sentinel
 * rows alone — that is what terminates the worker's offset-0 loop — and
 * [TrackDao.resetCheckedAndNoneCoverSentinels] is what puts them back in
 * play when a re-derivation actually wants them (a storage-mode change, the
 * once-per-version sweep). Without the reset, a switch from
 * read-from-audio-files to a copy-writing mode would never reach those
 * rows again: they would keep no durable copy the new mode exists to write.
 *
 * Room in-memory over the real schema, like [ArtistImageDaoTest] — the SQL
 * under test is the artifact.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class TrackDaoCoverSentinelTest {

    private lateinit var db: StashDatabase
    private lateinit var trackDao: TrackDao

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            StashDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
        trackDao = db.trackDao()
    }

    @After fun tearDown() = db.close()

    private suspend fun downloaded(id: Long, filePath: String = "/music/$id.flac"): Long {
        trackDao.insert(
            TrackEntity(
                id = id,
                title = "Title $id",
                artist = "Artist $id",
                album = "Album $id",
                filePath = filePath,
                isDownloaded = true,
                albumArtUrl = "https://art.example/$id.jpg",
            ),
        )
        return id
    }

    @Test
    fun `the checked-and-none sentinel keeps a row out of the sweep`() = runTest {
        val checked = downloaded(1)
        trackDao.setAlbumArtPath(checked, "")

        // Neither storage mode re-selects a checked-and-none row: the
        // sentinel is what drains the worker's offset-0 loop.
        assertTrue(trackDao.getTracksNeedingDownloadedArt(50, 0, includeEmbedded = false).isEmpty())
        assertTrue(trackDao.getTracksNeedingDownloadedArt(50, 0, includeEmbedded = true).isEmpty())
    }

    @Test
    fun `the reset puts the checked rows back in play`() = runTest {
        val checked = downloaded(1)
        trackDao.setAlbumArtPath(checked, "")

        trackDao.resetCheckedAndNoneCoverSentinels()

        // Back to IS NULL: the next sweep under whatever mode then in force
        // re-derives it — a copy-writing mode gets its chance at the durable
        // copy the old mode never wrote.
        assertEquals(listOf(1L), trackDao.getTracksNeedingDownloadedArt(50, 0, includeEmbedded = false).map { it.id })

        // And the sweep still drains after the fresh stamp: an embedded
        // address leaves the read-from-audio-files selection, joining only a
        // copy-writing mode's.
        trackDao.setAlbumArtPath(1, "embedded:/music/1.flac")
        assertTrue(trackDao.getTracksNeedingDownloadedArt(50, 0, includeEmbedded = false).isEmpty())
        assertEquals(listOf(1L), trackDao.getTracksNeedingDownloadedArt(50, 0, includeEmbedded = true).map { it.id })
    }

    @Test
    fun `durable addresses never re-enter, embedded ones only for a copy-writing mode`() = runTest {
        val durable = downloaded(1)
        trackDao.setAlbumArtPath(durable, "/data/user/0/com.stash.app/files/downloaded_art/cover_aaa.jpg")
        val embedded = downloaded(2)
        trackDao.setAlbumArtPath(embedded, "embedded:/music/2.flac")
        val neverChecked = downloaded(3)

        // Read from audio files: only the never-checked row.
        assertEquals(listOf(3L), trackDao.getTracksNeedingDownloadedArt(50, 0, includeEmbedded = false).map { it.id })
        // A copy-writing mode also re-derives the embedded row; the durable
        // one already carries what such a mode writes.
        assertEquals(
            setOf(2L, 3L),
            trackDao.getTracksNeedingDownloadedArt(50, 0, includeEmbedded = true).map { it.id }.toSet(),
        )
    }

    @Test
    fun `the reset leaves every other address and non-downloaded row alone`() = runTest {
        val checked = downloaded(1)
        trackDao.setAlbumArtPath(checked, "")
        val durable = downloaded(2)
        trackDao.setAlbumArtPath(durable, "/data/user/0/com.stash.app/files/downloaded_art/cover_bbb.jpg")
        val embedded = downloaded(3)
        trackDao.setAlbumArtPath(embedded, "embedded:/music/3.flac")
        trackDao.insert(
            TrackEntity(
                id = 4,
                title = "Stream only",
                artist = "Artist 4",
                album = "Album 4",
                filePath = null,
                isDownloaded = false,
            ),
        )
        trackDao.setAlbumArtPath(4, "")

        trackDao.resetCheckedAndNoneCoverSentinels()

        assertNull(trackDao.getById(1)?.albumArtPath)
        assertEquals(
            "/data/user/0/com.stash.app/files/downloaded_art/cover_bbb.jpg",
            trackDao.getById(2)?.albumArtPath,
        )
        assertEquals("embedded:/music/3.flac", trackDao.getById(3)?.albumArtPath)
        // The sentinel of a row the sweep never looks at (not downloaded) is
        // not the sweep's to reset.
        assertEquals("", trackDao.getById(4)?.albumArtPath)
    }

    @Test
    fun `getById answers the row the provider serves`() = runTest {
        val id = downloaded(7)

        val row = trackDao.getById(id)

        assertNotNull(row)
        assertEquals("/music/7.flac", row?.filePath)
        assertNull(trackDao.getById(999))
    }
}
