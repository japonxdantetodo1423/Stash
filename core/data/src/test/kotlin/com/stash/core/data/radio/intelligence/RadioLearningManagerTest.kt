package com.stash.core.data.radio.intelligence

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * What each interaction teaches, per the design: a like outweighs several plays, no single skip
 * sinks an artist, a late skip barely counts, repeats grow progressively, and a like taken back
 * reverts what the like taught.
 */
class RadioLearningManagerTest {

    private val manager = RadioLearningManager()
    private val profile = RadioLearningManager.SessionProfile()

    private fun played(id: Long = 1, artist: String = "Slowdive", title: String = "Alison") =
        RadioInteraction.Played(id, artist.lowercase(), "$artist|$title".lowercase())

    @Test
    fun `a played song raises its artist and itself`() {
        manager.apply(profile, played())

        assertThat(profile.artistScores["slowdive"]).isEqualTo(RadioLearningWeights.PLAYED_ARTIST)
        assertThat(profile.songScores["slowdive|alison"]).isEqualTo(RadioLearningWeights.PLAYED_SONG)
    }

    @Test
    fun `a like outweighs several plays`() {
        repeat(3) { manager.apply(profile, played()) }
        manager.apply(profile, RadioInteraction.Liked(2, "slowdive", "slowdive|machine gun"))

        val liked = profile.artistScores["slowdive"] ?: 0.0
        assertThat(liked).isGreaterThan(RadioLearningWeights.PLAYED_ARTIST * 3)
        assertThat(profile.songScores["slowdive|machine gun"]).isEqualTo(RadioLearningWeights.LIKE_SONG)
    }

    @Test
    fun `one skip never sinks an artist - and a late skip barely counts`() {
        manager.apply(profile, RadioInteraction.Skipped(1, "cocteau", "cocteau|heaven", positionRatio = 0.1f))

        val afterEarly = profile.artistScores["cocteau"] ?: 0.0
        assertThat(afterEarly).isEqualTo(RadioLearningWeights.SKIP_ARTIST)
        assertThat(afterEarly).isGreaterThan(-1.0) // a verdict, not a ban
        assertThat(profile.earlySkippedArtists).contains("cocteau")

        manager.apply(profile, RadioInteraction.Skipped(2, "mbv", "mbv|soon", positionRatio = 0.95f))
        assertThat(profile.artistScores["mbv"]).isEqualTo(RadioLearningWeights.LATE_SKIP_ARTIST)
        assertThat(profile.earlySkippedArtists).doesNotContain("mbv")
    }

    @Test
    fun `unlike reverts the like and no further`() {
        manager.apply(profile, RadioInteraction.Liked(1, "duster", "duster|inside out"))
        manager.apply(profile, RadioInteraction.Unliked(1, "duster", "duster|inside out"))

        assertThat(profile.artistScores["duster"]).isEqualTo(RadioLearningWeights.LIKE_ARTIST + RadioLearningWeights.UNLIKE_ARTIST)
        assertThat(profile.artistScores["duster"]).isGreaterThan(0.0)
        assertThat(profile.likedSongs).doesNotContain("duster|inside out")
    }

    @Test
    fun `repeats grow progressively and cap`() {
        val gains = (1..6).map { n ->
            val fresh = RadioLearningManager.SessionProfile()
            repeat(n) { manager.apply(fresh, RadioInteraction.Repeated(1, "low", "low|half")) }
            fresh.songScores["low|half"] ?: 0.0
        }

        assertThat(gains[1]).isGreaterThan(gains[0])
        assertThat(gains[2]).isGreaterThan(gains[1])
        assertThat(gains[3]).isGreaterThan(gains[2])
        // The cap: the 6th repetition teaches no more than the 5th.
        assertThat(gains[5]).isEqualTo(gains[4])
    }

    @Test
    fun `going back to a song teaches a mild positive for it`() {
        manager.apply(profile, RadioInteraction.ReturnedTo(1, "diiv", "diiv|dusted"))

        assertThat(profile.artistScores["diiv"]).isEqualTo(RadioLearningWeights.RETURNED_ARTIST)
        assertThat(profile.songScores["diiv|dusted"]).isEqualTo(RadioLearningWeights.RETURNED_SONG)
    }

    @Test
    fun `known means the profile reached the threshold`() {
        manager.apply(profile, played())
        assertThat(profile.isKnown("slowdive", "slowdive|alison")).isTrue()
        assertThat(profile.isKnown("unknown", "unknown|song")).isFalse()
    }

    @Test
    fun `a session rebuilds from its stored interactions in order`() {
        val at = 1_000L
        val rows = listOf(
            interactionRow(1, "low", "low|half", "Played", at),
            interactionRow(1, "low", "low|half", "Repeated", at + 1),
            interactionRow(2, "sonic youth", "sonic youth|teen age riot", "Skipped", at + 2, positionRatio = 0.05f),
        )

        val rebuilt = RadioLearningManager.SessionProfile()
        rebuilt.rebuildFrom(rows) { interaction -> manager.apply(rebuilt, interaction) }

        // One play then one repeat: the play's gain plus the first repetition's.
        assertThat(rebuilt.songScores["low|half"])
            .isEqualTo(RadioLearningWeights.PLAYED_SONG + RadioLearningWeights.repeatGain(1))
        assertThat(rebuilt.earlySkippedArtists).contains("sonic youth")
    }

    private fun interactionRow(
        trackId: Long,
        artistKey: String,
        songKey: String,
        kind: String,
        at: Long,
        positionRatio: Float? = null,
    ) = com.stash.core.data.db.entity.RadioInteractionEntity(
        id = at,
        sessionId = 1L,
        trackId = trackId,
        kind = kind,
        positionRatio = positionRatio,
        artistKey = artistKey,
        songKey = songKey,
        at = at,
    )
}
