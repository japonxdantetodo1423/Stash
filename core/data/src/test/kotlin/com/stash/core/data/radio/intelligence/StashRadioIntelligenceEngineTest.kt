package com.stash.core.data.radio.intelligence

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.prefs.SmartRadioPreference
import com.stash.core.data.radio.RadioStation
import com.stash.core.model.Track
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * The engine as the player uses it: a station opens with its engine's own first song (the seed,
 * exactly where the player's start paths and the sheet's preview expect), the rest of the batch is
 * re-ranked, a grow takes from the pool rather than the station directly, the lessons change the
 * next plan, and an off (learning OFF) preference changes nothing anywhere.
 */
class StashRadioIntelligenceEngineTest {

    private val history: RadioHistoryRepository = mockk(relaxed = true) {
        every { artistAffinityKey(any()) } answers { firstArg<String>().trim().lowercase() }
        every { songAffinityKey(any(), any()) } answers {
            firstArg<String>().trim().lowercase() + "|" + secondArg<String>().trim().lowercase()
        }
    }
    private val trackDao: TrackDao = mockk(relaxed = true)
    private var chosen: SmartRadioConfig = SmartRadioConfig()

    /** The engine, its like-lookup scope on the test's scheduler so a like lands deterministically. */
    private fun CoroutineScope.makeEngine() = StashRadioIntelligenceEngineImpl(
        history = history,
        learning = RadioLearningManager(),
        analyzer = RadioPreferenceAnalyzer(history),
        recommender = RadioRecommendationEngine(),
        preference = object : SmartRadioPreference by SmartRadioPreference.Default {
            override val config: kotlinx.coroutines.flow.Flow<SmartRadioConfig> =
                kotlinx.coroutines.flow.flow { emit(chosen) }
            override suspend fun current(): SmartRadioConfig = chosen
            override suspend fun setLearningMode(mode: RadioLearningMode) = Unit
            override suspend fun setPolicy(policy: RadioProfilePolicy) = Unit
            override suspend fun setQueueSize(size: RadioQueueSizeMode) = Unit
            override suspend fun setDiscovery(level: RadioDiscoveryLevel) = Unit
        },
        trackDao = trackDao,
    ).also { it.scope = this }

    private fun track(id: Long, title: String, artist: String) =
        Track(id = id, title = title, artist = artist, youtubeId = "v$id", isStreamable = true)

    private class FakeStation(val batches: List<List<Track>>) : RadioStation {
        var served = 0
        override suspend fun nextBatch(): List<Track> = batches.getOrNull(served++) ?: emptyList()
    }

    /** The empty-history stubs every profile read takes (nothing known: the engine's order rules ties). */
    private fun stubEmptyHistory() {
        coEvery { history.recentlyHeardSongKeys(any()) } returns emptySet()
        coEvery { history.globalArtistPlays(any()) } returns emptyList()
        coEvery { history.globalSongPlays(any()) } returns emptyList()
        coEvery { history.globalLikedSongs() } returns emptyList()
        coEvery { history.globalEarlySkippedArtists(any(), any()) } returns emptyList()
        coEvery { history.tasteArtistKeys() } returns emptySet()
    }

    @Test
    fun `a station opens with its engine's first song, the rest re-ranked`() = runTest {
        stubEmptyHistory()
        val engine = makeEngine()
        // The engine's batch happens to lead with Duster; nothing is known yet, so the engine's own
        // order decides: the first song is kept (the seed's place), the rest keep their order.
        val batch = listOf(
            track(1, "Inside Out", "Duster"),
            track(2, "Alison", "Slowdive"),
            track(3, "Vapour Trail", "Ride"),
        )

        val opening = engine.stationStarted(
            seedLabel = "Slowdive",
            seedArtists = listOf("Slowdive"),
            engineKey = "Fake",
            station = FakeStation(emptyList()),
            firstBatch = batch,
            nowMs = 1_000L,
        )!!

        assertThat(opening.ordered.first().id).isEqualTo(1L) // the engine's first song kept
        assertThat(opening.ordered.map { it.id }.sorted()).containsExactly(1L, 2L, 3L).inOrder()
        assertThat(opening.stationIds).containsExactly(1L, 2L, 3L)
        assertThat(opening.reasons[1L]!!.kind).isEqualTo(SongReason.Kind.SEED)
    }

    @Test
    fun `a lesson moves the songs of its artist up the next plan`() = runTest {
        stubEmptyHistory()
        val engine = makeEngine()
        val batch = listOf(
            track(1, "Seed", "Seeders"),
            track(2, "A", "Duster"),
            track(3, "B", "Slowdive"),
        )
        engine.stationStarted("Seeders", listOf("Seeders"), "Fake", null, batch, 1_000L)

        coEvery { trackDao.getById(3L) } returns com.stash.core.data.db.entity.TrackEntity(
            id = 3, title = "B", artist = "Slowdive", isStreamable = true,
        )
        // They played (and loved) Slowdive.
        engine.observed(3, "Slowdive", "B", RadioObservation.PLAYED)
        engine.observed(3, "Slowdive", "B", RadioObservation.PLAYED)
        engine.observedLike(trackId = 3, liked = true)
        testScheduler.advanceUntilIdle() // the like lookup, on the test scheduler

        val movable = listOf(
            QueuedSong(2, 0, "Duster", "A", 0, 2),
            QueuedSong(3, 0, "Slowdive", "B", 1, 2),
        )
        val plan = engine.planQueue(movable, futureSizeTotal = 2)!!

        assertThat(plan.newOrder.map { it.id }).containsExactly(3L, 2L).inOrder()
        assertThat(plan.isNoOp).isFalse()
    }

    @Test
    fun `an early skip cools the skipped song and its artist`() = runTest {
        stubEmptyHistory()
        val engine = makeEngine()
        val batch = listOf(
            track(1, "Seed", "Seeders"),
            track(2, "A", "Duster"),
            track(3, "B", "Duster"),
        )
        engine.stationStarted("Seeders", listOf("Seeders"), "Fake", null, batch, 1_000L)

        engine.observed(2, "Duster", "A", RadioObservation.SKIPPED, positionRatio = 0.05f)

        val movable = listOf(
            QueuedSong(2, 0, "Duster", "A", 0, 2),
            QueuedSong(3, 0, "Duster", "B", 1, 2),
        )
        // The artist-level cooling touches both songs; the song-level cooling only the skipped
        // one: the plan puts the untouched sibling first — the skipped song cools below its equals
        // (the −0.25 the gesture taught and the session's −2.0 both key on the skipped song).
        val plan = engine.planQueue(movable, futureSizeTotal = 2)!!
        assertThat(plan.newOrder.map { it.id }).containsExactly(3L, 2L).inOrder()
        assertThat(plan.isNoOp).isFalse()
    }

    @Test
    fun `nextCandidates pools the station's batches and takes what was asked`() = runTest {
        stubEmptyHistory()
        val engine = makeEngine()
        val station = FakeStation(
            listOf(
                listOf(track(10, "a", "X"), track(11, "b", "Y")),
                listOf(track(12, "c", "X"), track(13, "d", "Y")),
            ),
        )
        engine.stationStarted("X", listOf("X"), "Fake", station, listOf(track(1, "s", "X")), 1_000L)

        val three = engine.nextCandidates(3)!!

        assertThat(three).hasSize(3) // one batch of 2 + 1 pooled from the next
        assertThat(station.served).isEqualTo(2)
    }

    @Test
    fun `a grow of a limited mode asks for exactly the refill`() = runTest {
        stubEmptyHistory()
        chosen = SmartRadioConfig(queueSize = RadioQueueSizeMode.FIFTY)
        val engine = makeEngine()
        engine.stationStarted("X", listOf("X"), "Fake", FakeStation(emptyList()), listOf(track(1, "s", "X")), 1_000L)

        assertThat(engine.growWanted(futureRemaining = 10, unlimitedDefault = 20)).isEqualTo(40)
        assertThat(engine.growWanted(futureRemaining = 60, unlimitedDefault = 20)).isEqualTo(0)
    }

    @Test
    fun `learning off opens no session and the player's own station stays in charge`() = runTest {
        chosen = SmartRadioConfig(learningMode = RadioLearningMode.OFF)
        val engine = makeEngine()

        val opening = engine.stationStarted("X", listOf("X"), "Fake", null, listOf(track(1, "s", "X")), 1_000L)

        assertThat(opening).isNull()
        assertThat(engine.active).isFalse()
        assertThat(engine.growWanted(10, unlimitedDefault = 20)).isEqualTo(20) // the player's own grow
    }

    @Test
    fun `ending the session closes it`() = runTest {
        stubEmptyHistory()
        val engine = makeEngine()
        engine.stationStarted("First", listOf("First"), "Fake", null, listOf(track(1, "s", "First")), 1_000L)
        assertThat(engine.active).isTrue()

        engine.stationEnded(2_000L)

        assertThat(engine.active).isFalse()
        engine.observed(1, "First", "s", RadioObservation.PLAYED) // no session: nothing happens
    }
}
