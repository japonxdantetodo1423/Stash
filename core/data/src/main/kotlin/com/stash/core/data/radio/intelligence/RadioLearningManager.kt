package com.stash.core.data.radio.intelligence

import com.stash.core.data.db.entity.RadioInteractionEntity
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One station's in-session taste, as it stands right now: raw scores per artist, song and album,
 * the songs repeated on purpose, and the artists the listener skipped early (which play much cooler
 * for the rest of the station). Rebuilt from the session's stored interactions after a process
 * death, so a station restarted keeps everything it learnt.
 *
 * The weights are [RadioLearningWeights]'s; this class only applies them. Two rules from the
 * design are enforced here, not in the weights:
 * - A skip late in a song (past [RadioLearningWeights.LATE_SKIP_RATIO]) is barely a skip at all:
 *   they basically heard it.
 * - Repeats grow progressively: the second listen of the same song teaches more than the first,
 *   the third more still, capped ([RadioLearningWeights.repeatGain]).
 */
@Singleton
class RadioLearningManager @Inject constructor() {

    /** The live profile of one station. Main-thread confined by its single writer (the engine). */
    class SessionProfile {
        val artistScores = HashMap<String, Double>()
        val songScores = HashMap<String, Double>()

        /** The album dimension (design section 5): `artist|album` keys, fed by likes, which know the album. */
        val albumScores = HashMap<String, Double>()
        val repeats = HashMap<Long, Int>()
        val earlySkippedArtists = HashSet<String>()
        val earlySkippedSongs = HashSet<String>()
        val playedSongs = HashSet<String>()
        val likedSongs = HashSet<String>()

        /** The strongest artists so far, best first: the reasons the recommender names. */
        fun topArtists(limit: Int = 5): List<Pair<String, Double>> =
            artistScores.entries.filter { it.value > RadioLearningWeights.KNOWN_THRESHOLD }
                .sortedByDescending { it.value }.take(limit).map { it.key to it.value }

        fun rebuildFrom(rows: List<RadioInteractionEntity>, apply: (RadioInteraction) -> Unit) {
            // Oldest first (the DAO orders them), so the repeats grow in the order they happened.
            for (row in rows) {
                apply(row.toInteraction())
            }
        }

        fun scoreOf(artistKey: String, songKey: String): Double =
            (artistScores[artistKey] ?: 0.0) + (songScores[songKey] ?: 0.0)

        fun isKnown(artistKey: String, songKey: String): Boolean =
            (artistScores[artistKey] ?: 0.0) >= RadioLearningWeights.KNOWN_THRESHOLD ||
                (songScores[songKey] ?: 0.0) >= RadioLearningWeights.KNOWN_THRESHOLD
    }

    /** The album key of a liked song's row words: the artist's own album words, folded once. */
    fun albumKey(artist: String, album: String): String =
        artist.trim().lowercase() + "|" + album.trim().lowercase()

    /** Applies one interaction to [profile]; returns the same interaction for the caller to persist. */
    fun apply(profile: SessionProfile, interaction: RadioInteraction) {
        when (interaction) {
            is RadioInteraction.Played -> {
                bump(profile.artistScores, interaction.artistKey, RadioLearningWeights.PLAYED_ARTIST)
                bump(profile.songScores, interaction.songKey, RadioLearningWeights.PLAYED_SONG)
                profile.playedSongs += interaction.songKey
            }
            is RadioInteraction.Skipped -> {
                if (interaction.positionRatio >= RadioLearningWeights.LATE_SKIP_RATIO) {
                    // They basically heard it: barely a verdict.
                    bump(profile.artistScores, interaction.artistKey, RadioLearningWeights.LATE_SKIP_ARTIST)
                    bump(profile.songScores, interaction.songKey, RadioLearningWeights.LATE_SKIP_SONG)
                } else {
                    bump(profile.artistScores, interaction.artistKey, RadioLearningWeights.SKIP_ARTIST)
                    bump(profile.songScores, interaction.songKey, RadioLearningWeights.SKIP_SONG)
                    profile.earlySkippedArtists += interaction.artistKey
                    profile.earlySkippedSongs += interaction.songKey
                }
            }
            is RadioInteraction.Liked -> {
                bump(profile.artistScores, interaction.artistKey, RadioLearningWeights.LIKE_ARTIST)
                bump(profile.songScores, interaction.songKey, RadioLearningWeights.LIKE_SONG)
                profile.likedSongs += interaction.songKey
            }
            is RadioInteraction.Unliked -> {
                // Reverts what a like taught, and no further (never below neutral on its own).
                bump(profile.artistScores, interaction.artistKey, RadioLearningWeights.UNLIKE_ARTIST)
                bump(profile.songScores, interaction.songKey, RadioLearningWeights.UNLIKE_SONG)
                profile.likedSongs -= interaction.songKey
            }
            is RadioInteraction.Repeated -> {
                val seen = (profile.repeats[interaction.trackId] ?: 0) + 1
                profile.repeats[interaction.trackId] = seen
                val gain = RadioLearningWeights.repeatGain(seen)
                bump(profile.artistScores, interaction.artistKey, gain)
                bump(profile.songScores, interaction.songKey, gain)
                profile.playedSongs += interaction.songKey
            }
            is RadioInteraction.ReturnedTo -> {
                bump(profile.artistScores, interaction.artistKey, RadioLearningWeights.RETURNED_ARTIST)
                bump(profile.songScores, interaction.songKey, RadioLearningWeights.RETURNED_SONG)
            }
        }
    }

    private fun bump(scores: HashMap<String, Double>, key: String, by: Double) {
        scores[key] = (scores[key] ?: 0.0) + by
    }

    companion object {
        /** Reads a stored row back as the interaction it was (the reason [RadioInteraction] has a stable kind string). */
        fun RadioInteractionEntity.toInteraction(): RadioInteraction {
            val trackId = trackId
            val artistKey = artistKey
            val songKey = songKey
            return when (kind) {
                "Played" -> RadioInteraction.Played(trackId, artistKey, songKey)
                "Skipped" -> RadioInteraction.Skipped(trackId, artistKey, songKey, positionRatio ?: 0f)
                "Liked" -> RadioInteraction.Liked(trackId, artistKey, songKey)
                "Unliked" -> RadioInteraction.Unliked(trackId, artistKey, songKey)
                "Repeated" -> RadioInteraction.Repeated(trackId, artistKey, songKey)
                "ReturnedTo" -> RadioInteraction.ReturnedTo(trackId, artistKey, songKey)
                else -> RadioInteraction.Played(trackId, artistKey, songKey)
            }
        }
    }
}
