package com.stash.core.data.radio

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** The fourth radio: the seed's own song opens, the listener's most-present artists follow, an
 * artist with nothing left is passed over, no song twice, and an empty library is "not available". */
class SmartRadioStationEngineTest {

    private val tracks: TrackDao = mockk(relaxed = true)

    private fun entity(id: Long, title: String, artist: String) = TrackEntity(
        id = id, title = title, artist = artist, isDownloaded = true, isStreamable = true,
    )

    private fun library(artist: String, rows: List<TrackEntity>) {
        every { tracks.getByArtist(artist, any(), any()) } returns flowOf(rows)
    }

    private fun engine() = SmartRadioStationEngine(tracks)

    @Test
    fun `the station opens with the seed's own song, then the listener's artists`() = runTest {
        coEvery { tracks.getInLibraryCount() } returns 3
        coEvery { tracks.getTopArtistsInLibrary(any()) } returns listOf("Slowdive", "Duster")
        coEvery { tracks.findAllByExactWords("Fade Into You", "Mazzy Star") } returns
            listOf(entity(1, "Fade Into You", "Mazzy Star"))
        library("Mazzy Star", listOf(entity(1, "Fade Into You", "Mazzy Star")))
        library("Slowdive", listOf(entity(2, "Alison", "Slowdive")))
        library("Duster", listOf(entity(3, "Inside Out", "Duster")))

        val (_, first) = engine().start(RadioSeed.Song("Fade Into You", "Mazzy Star"))

        // The seed the listener tapped first; the seed artist has nothing else, so it is passed
        // over; Slowdive and Duster follow.
        assertThat(first.map { it.id }).containsExactly(1L, 2L, 3L).inOrder()
    }

    @Test
    fun `an artist with nothing left is passed over, never a blocker`() = runTest {
        coEvery { tracks.getInLibraryCount() } returns 2
        coEvery { tracks.getTopArtistsInLibrary(any()) } returns listOf("Slowdive", "Ghost")
        coEvery { tracks.findAllByExactWords(any(), any()) } returns emptyList()
        library("Slowdive", listOf(entity(2, "Alison", "Slowdive")))
        library("Ghost", emptyList())

        val (_, first) = engine().start(RadioSeed.Artist("Slowdive"))

        assertThat(first.map { it.id }).containsExactly(2L)
    }

    @Test
    fun `no song plays twice, however long the station grows`() = runTest {
        coEvery { tracks.getInLibraryCount() } returns 4
        coEvery { tracks.getTopArtistsInLibrary(any()) } returns listOf("Slowdive", "Duster")
        coEvery { tracks.findAllByExactWords(any(), any()) } returns emptyList()
        library("Slowdive", listOf(entity(2, "Alison", "Slowdive"), entity(4, "Souls", "Slowdive")))
        library("Duster", listOf(entity(3, "Inside Out", "Duster"), entity(5, "Gold", "Duster")))

        val (station, first) = engine().start(RadioSeed.Artist("Slowdive"))
        val all = first.map { it.id } + station.nextBatch().map { it.id } + station.nextBatch().map { it.id }

        assertThat(all.distinct()).isEqualTo(all)
        assertThat(all).isNotEmpty()
    }

    @Test
    fun `an empty library is not available, and never a crash`() = runTest {
        coEvery { tracks.getInLibraryCount() } returns 0

        assertThat(engine().available()).isFalse()
    }
}
