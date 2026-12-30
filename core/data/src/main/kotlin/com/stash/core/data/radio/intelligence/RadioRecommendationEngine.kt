package com.stash.core.data.radio.intelligence

import com.stash.core.data.radio.intelligence.RadioLearningWeights.ALBUM_WEIGHT
import com.stash.core.data.radio.intelligence.RadioLearningWeights.ENGINE_ORDER_WEIGHT
import com.stash.core.data.radio.intelligence.RadioLearningWeights.RECENT_HEARD_PENALTY
import com.stash.core.data.radio.intelligence.RadioLearningWeights.SCORE_CEIL
import com.stash.core.data.radio.intelligence.RadioLearningWeights.SCORE_FLOOR
import com.stash.core.data.radio.intelligence.RadioLearningWeights.SESSION_EARLY_SKIP_ARTIST
import com.stash.core.data.radio.intelligence.RadioLearningWeights.SESSION_EARLY_SKIP_SONG
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Ranks a station's songs by what the listener has taught it: the candidate batches the engine
 * found (so the queue OPENS smart and GROWS smart) and the songs already queued (so the future
 * REORDERS smart). Pure scoring — the queue's own rules (protection, spacing, discovery steering)
 * are [RadioQueueManager]'s; the apply-side is the player's.
 *
 * The two engines collaborate, as the design asks: the station engine's own order still counts
 * ([ENGINE_ORDER_WEIGHT] — its candidates are not noise to be discarded), and Stash's learning
 * moves songs up and down ON TOP of that, never replacing the station wholesale. The album
 * dimension counts beside artist and song ([ALBUM_WEIGHT]) wherever the profile knows the album.
 */
@Singleton
class RadioRecommendationEngine @Inject constructor() {

    /** What the scorer needs to know about one song. */
    data class Candidate(
        val trackId: Long,
        val artist: String,
        val title: String,
        /** The album, when the queue or the row knows it (empty when it does not). */
        val album: String = "",
        /** Where the station's engine put it (0 first) — its own opinion, kept as a mild bias. */
        val engineOrdinal: Int,
        val batchSize: Int,
    )

    /** The mutable context one scoring run shares (the session as it stands right now). */
    data class Scoring(
        val combined: RadioPreferenceAnalyzer.CombinedProfile,
        /** Song keys heard anywhere in the last [com.stash.core.data.recs.Freshness.NO_REPEAT_DAYS] days. */
        val heardRecently: Set<String>,
        /** The session's live profile: the early-skip sets and repeats live there. */
        val session: RadioLearningManager.SessionProfile?,
        /** The station's seed artists, so the reason can say "near the seed". */
        val seedArtists: Set<String>,
    )

    /** One scored song, ready for the queue or the planner. */
    data class Scored(
        val candidate: Candidate,
        val score: Double,
        val known: Boolean,
        val reason: SongReason,
    )

    private fun keys(history: RadioHistoryRepository, candidate: Candidate): Triple<String, String, String> {
        val artistKey = history.artistAffinityKey(candidate.artist)
        val songKey = history.songAffinityKey(candidate.artist, candidate.title)
        val albumKey = if (candidate.album.isBlank()) "" else
            candidate.artist.trim().lowercase() + "|" + candidate.album.trim().lowercase()
        return Triple(artistKey, songKey, albumKey)
    }

    fun score(history: RadioHistoryRepository, scoring: Scoring, candidate: Candidate): Scored {
        val (artistKey, songKey, albumKey) = keys(history, candidate)
        val combined = scoring.combined
        val artistScore = (combined.artistScores[artistKey] ?: 0.0)
        val songScore = (combined.songScores[songKey] ?: 0.0)
        val albumScore = if (albumKey.isBlank()) 0.0 else (combined.albumScores[albumKey] ?: 0.0)
        val engineBias = ENGINE_ORDER_WEIGHT *
            (if (candidate.batchSize <= 1) 0.5 else 1.0 - candidate.engineOrdinal.toDouble() / candidate.batchSize)
        val heardPenalty = if (songKey in scoring.heardRecently) RECENT_HEARD_PENALTY else 0.0
        val sessionEarlySkip = scoring.session?.let { s ->
            (if (artistKey in s.earlySkippedArtists) SESSION_EARLY_SKIP_ARTIST else 0.0) +
                (if (songKey in s.earlySkippedSongs) SESSION_EARLY_SKIP_SONG else 0.0)
        } ?: 0.0
        val raw = artistScore + songScore + albumScore * ALBUM_WEIGHT + engineBias + heardPenalty + sessionEarlySkip
        val score = raw.coerceIn(SCORE_FLOOR, SCORE_CEIL)

        val known = artistKey in combined.knownArtists || songKey in combined.likedSongKeys ||
            (combined.artistScores[artistKey] ?: 0.0) >= RadioLearningWeights.KNOWN_THRESHOLD
        val reason = when {
            artistKey in scoring.seedArtists -> SongReason(SongReason.Kind.SEED, candidate.artist)
            songKey in combined.likedSongKeys -> SongReason(SongReason.Kind.SONG_YOU_LIKE, candidate.title)
            (combined.artistScores[artistKey] ?: 0.0) >= RadioLearningWeights.KNOWN_THRESHOLD ->
                SongReason(SongReason.Kind.ARTIST_YOU_LIKE, candidate.artist)
            artistScore + songScore > 0 -> SongReason(SongReason.Kind.NEW_NEAR_TASTE, combined.topArtists.firstOrNull())
            else -> SongReason(SongReason.Kind.STATION_PICK, candidate.artist)
        }
        return Scored(candidate, score, known, reason)
    }

    /**
     * A batch in the order the listener's taste asks for: the engine's candidates scored, best
     * first, with the reasons kept. The engine's own order breaks ties (a station that learnt
     * nothing yet stays exactly as the engine built it).
     */
    fun rankBatch(
        history: RadioHistoryRepository,
        scoring: Scoring,
        candidates: List<Candidate>,
    ): List<Scored> = candidates
        .map { score(history, scoring, it) }
        .sortedWith(compareByDescending<Scored> { it.score }.thenBy { it.candidate.engineOrdinal })
}
