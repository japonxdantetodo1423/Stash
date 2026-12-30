package com.stash.core.data.radio.intelligence

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.radio.RadioStation
import com.stash.core.model.Track
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** The station's candidate pool: batches are pulled ahead of the queue's asking, and once the
 * engine says the station is over it stays over. */
class RadioContinuationLoaderTest {

    private fun track(id: Long) = Track(id = id, title = "t$id", artist = "a", youtubeId = "v$id", isStreamable = true)

    private class FakeStation(val batches: List<List<Track>>) : RadioStation {
        var served = 0
        override suspend fun nextBatch(): List<Track> = batches.getOrNull(served++) ?: emptyList()
    }

    @Test
    fun `take pools across batches until it has enough`() = runTest {
        val station = FakeStation(
            listOf(
                listOf(track(1), track(2)),
                listOf(track(3), track(4), track(5)),
            ),
        )
        val loader = RadioContinuationLoader(station)

        val taken = loader.take(4)

        assertThat(taken.map { it.id }).containsExactly(1L, 2L, 3L, 4L).inOrder()
        assertThat(loader.pooled).isEqualTo(1) // the fifth song stays pooled for the next take
        assertThat(loader.isExhausted).isFalse()
    }

    @Test
    fun `an empty batch ends the station, once and for all`() = runTest {
        val station = FakeStation(listOf(listOf(track(1)), emptyList()))
        val loader = RadioContinuationLoader(station)

        loader.take(3)
        val more = loader.take(3)

        assertThat(more).isEmpty()
        assertThat(loader.isExhausted).isTrue()
        assertThat(station.served).isEqualTo(2) // the empty batch is asked for once, never again
    }

    @Test
    fun `a station that throws gives what the pool still holds`() = runTest {
        val station = object : RadioStation {
            var thrown = false
            override suspend fun nextBatch(): List<Track> =
                if (!thrown) { thrown = true; listOf(track(1), track(2)) } else error("network")
        }
        val loader = RadioContinuationLoader(station)

        assertThat(loader.take(5).map { it.id }).containsExactly(1L, 2L).inOrder()
        // The pool is empty and the engine keeps failing: this take answers nothing, not a crash.
        assertThat(loader.take(5)).isEmpty()
    }
}
