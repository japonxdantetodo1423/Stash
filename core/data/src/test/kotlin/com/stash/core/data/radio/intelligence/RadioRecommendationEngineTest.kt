package com.stash.core.data.radio.intelligence

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import org.junit.Test

/**
 * How a batch's songs are scored: the learned profile leads, the engine's own order breaks ties
 * and still counts, a song heard recently plays cooler, and an artist skipped early in this same
 * station plays much cooler — with the reason each song is queued by.
 */
class RadioRecommendationEngineTest {

    private val history: RadioHistoryRepository = mockk(relaxed = true) {
        every { artistAffinityKey(any()) } answers { firstArg<String>().trim().lowercase() }
        every { songAffinityKey(any(), any()) } answers {
            firstArg<String>().trim().lowercase() + "|" + secondArg<String>().trim().lowercase()
        }
    }
    private val recommender = RadioRecommendationEngine()

    private fun candidate(id: Long, title: String, artist: String, ordinal: Int, size: Int) =
        RadioRecommendationEngine.Candidate(
            trackId = id,
            artist = artist,
            title = title,
            engineOrdinal = ordinal,
            batchSize = size,
        )

    private fun scoring(
        artists: Map<String, Double> = emptyMap(),
        songs: Map<String, Double> = emptyMap(),
        heard: Set<String> = emptySet(),
        session: RadioLearningManager.SessionProfile? = null,
        seed: Set<String> = emptySet(),
    ) = RadioRecommendationEngine.Scoring(
        combined = RadioPreferenceAnalyzer.CombinedProfile(
            artistScores = artists,
            songScores = songs,
            knownArtists = artists.filterValues { it >= RadioLearningWeights.KNOWN_THRESHOLD }.keys,
            likedSongKeys = songs.keys,
            topArtists = artists.keys.toList(),
        ),
        heardRecently = heard,
        session = session,
        seedArtists = seed,
    )

    @Test
    fun `the engine's own order breaks ties - an empty profile keeps the batch as it came`() {
        val batch = (0 until 4).map { candidate(it.toLong(), "t$it", "a$it", it, 4) }

        val ranked = recommender.rankBatch(history, scoring(), batch)

        assertThat(ranked.map { it.candidate.trackId }).containsExactly(0L, 1L, 2L, 3L).inOrder()
    }

    @Test
    fun `a liked artist leads the batch`() {
        val batch = listOf(
            candidate(1, "a", "Duster", 0, 3),
            candidate(2, "b", "Slowdive", 1, 3),
            candidate(3, "c", "Ride", 2, 3),
        )

        val ranked = recommender.rankBatch(
            history,
            scoring(artists = mapOf("slowdive" to 4.0)),
            batch,
        )

        assertThat(ranked.first().candidate.trackId).isEqualTo(2L)
    }

    @Test
    fun `a song heard recently plays cooler than a fresh one`() {
        val fresh = candidate(1, "a", "X", 0, 2)
        val heard = candidate(2, "b", "X", 1, 2)

        val scoring = scoring(heard = setOf("x|b"))
        val freshScore = recommender.score(history, scoring, fresh).score
        val heardScore = recommender.score(history, scoring, heard).score

        assertThat(heardScore).isLessThan(freshScore)
    }

    @Test
    fun `an artist skipped early in this station plays much cooler`() {
        val other = candidate(1, "a", "Neutral", 0, 2)
        val skipped = candidate(2, "b", "Skipped Artist", 1, 2)
        val session = RadioLearningManager.SessionProfile().apply {
            earlySkippedArtists += "skipped artist"
            earlySkippedSongs += "skipped artist|b"
        }

        val scoring = scoring(session = session)
        val otherScore = recommender.score(history, scoring, other).score
        val skippedScore = recommender.score(history, scoring, skipped).score

        assertThat(skippedScore).isLessThan(otherScore)
        assertThat(otherScore - skippedScore).isAtLeast(3.0)
    }

    @Test
    fun `the reasons say what the score was built on`() {
        val seed = candidate(1, "s", "Seedy", 0, 3)
        val likedSong = candidate(2, "l", "LikedArtist", 1, 3)
        val likedArtist = candidate(3, "n", "LikedArtist", 2, 3)
        val pick = candidate(4, "p", "Nobody", 3, 4)

        val scoring = scoring(
            songs = mapOf("likedartist|l" to 3.0),
            artists = mapOf("likedartist" to 3.0),
            seed = setOf("seedy"),
        )

        assertThat(recommender.score(history, scoring, seed).reason.kind).isEqualTo(SongReason.Kind.SEED)
        assertThat(recommender.score(history, scoring, likedSong).reason.kind).isEqualTo(SongReason.Kind.SONG_YOU_LIKE)
        assertThat(recommender.score(history, scoring, likedArtist).reason.kind).isEqualTo(SongReason.Kind.ARTIST_YOU_LIKE)
        assertThat(recommender.score(history, scoring, pick).reason.kind).isEqualTo(SongReason.Kind.STATION_PICK)
    }

    @Test
    fun `reasons survive their encoded form`() {
        val reason = SongReason(SongReason.Kind.ARTIST_YOU_LIKE, "Slowdive")

        val back = SongReason.parse(reason.encode())

        assertThat(back.kind).isEqualTo(SongReason.Kind.ARTIST_YOU_LIKE)
        assertThat(back.detail).isEqualTo("Slowdive")
    }
}
