package com.stash.core.data.radio.intelligence

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.radio.RadioEngine
import com.stash.core.data.radio.RadioEngineId
import com.stash.core.data.radio.RadioSeed
import com.stash.core.data.radio.RadioStation
import com.stash.core.model.Track
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** The hybrid pool: the primary's candidates keep their order, the others' join behind and deduped
 * by the app's own song key, an engine that can't serve is skipped, and the others are asked only
 * when the queue takes. */
class RadioHybridCandidatesTest {

    private fun track(id: Long, title: String, artist: String = "a") =
        Track(id = id, title = title, artist = artist, youtubeId = "v$id", isStreamable = true)

    private class FakeStation(val batches: List<List<Track>>) : RadioStation {
        var served = 0
        override suspend fun nextBatch(): List<Track> = batches.getOrNull(served++) ?: emptyList()
    }

    /** [fail] makes start() throw: an engine that cannot serve this seed (no account, a dead cookie). */
    private class FakeEngine(
        override val id: RadioEngineId,
        val batches: List<List<Track>> = emptyList(),
        val fail: Boolean = false,
    ) : RadioEngine {
        var started = 0
        override suspend fun start(seed: RadioSeed): Pair<RadioStation, List<Track>> {
            started++
            if (fail) error("no account")
            return FakeStation(batches) to emptyList()
        }
    }

    @Test
    fun `the primary's candidates keep their order and the others' join behind, deduped`() = runTest {
        val primary = RadioContinuationLoader(FakeStation(listOf(listOf(track(1, "One"), track(2, "Two")))))
        val other = FakeEngine(RadioEngineId.CLASSIC, listOf(listOf(track(3, "Three"), track(1, "One"))))
        val pool = RadioHybridCandidates(listOf(other), RadioSeed.Song("One", "a"), primary)

        val taken = pool.take(4)

        // The other engine's second copy of "One" is dropped: the same song queues once.
        assertThat(taken.map { it.id }).containsExactly(1L, 2L, 3L).inOrder()
    }

    @Test
    fun `an engine that cannot serve is skipped, never a crash`() = runTest {
        val primary = RadioContinuationLoader(FakeStation(listOf(listOf(track(1, "One"), track(2, "Two")))))
        val broken = FakeEngine(RadioEngineId.YOUTUBE_MUSIC, fail = true)
        val pool = RadioHybridCandidates(listOf(broken), RadioSeed.Song("One", "a"), primary)

        assertThat(pool.take(4).map { it.id }).containsExactly(1L, 2L).inOrder()
        assertThat(pool.take(4).map { it.id }).isEmpty()
    }

    @Test
    fun `the other engines are asked only when the queue takes`() = runTest {
        val primary = RadioContinuationLoader(FakeStation(listOf(listOf(track(1, "One")))))
        val other = FakeEngine(RadioEngineId.CLASSIC, listOf(listOf(track(3, "Three"))))
        val pool = RadioHybridCandidates(listOf(other), RadioSeed.Song("One", "a"), primary)

        assertThat(other.started).isEqualTo(0) // the station opened without waiting on anyone

        pool.take(2)

        assertThat(other.started).isEqualTo(1)
        pool.take(2)
        assertThat(other.started).isEqualTo(1) // opened once, kept for the session
    }

    @Test
    fun `a song is never handed out twice across grows`() = runTest {
        val primary = RadioContinuationLoader(FakeStation(listOf(listOf(track(1, "One"), track(2, "Two")))))
        val other = FakeEngine(RadioEngineId.CLASSIC, listOf(listOf(track(3, "Three"), track(1, "One"))))
        val pool = RadioHybridCandidates(listOf(other), RadioSeed.Song("One", "a"), primary)

        val first = pool.take(2)
        val second = pool.take(3)

        assertThat(first.map { it.id }).containsExactly(1L, 2L).inOrder()
        assertThat(second.map { it.id }).containsExactly(3L)
        assertThat((first + second).map { it.id }).containsNoDuplicates()
    }

    @Test
    fun `a dry other engine does not keep the next grow from trying the primary again`() = runTest {
        val primary = RadioContinuationLoader(
            FakeStation(listOf(listOf(track(1, "One")), emptyList())),
        )
        val pool = RadioHybridCandidates(emptyList(), RadioSeed.Song("One", "a"), primary)

        assertThat(pool.take(3).map { it.id }).containsExactly(1L)
        // The primary's station is over: the take answers nothing, and stays calm about it.
        assertThat(pool.take(3)).isEmpty()
    }
}
