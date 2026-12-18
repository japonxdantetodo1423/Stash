package com.stash.core.data.radio.intelligence

import com.stash.core.data.radio.intelligence.RadioLearningWeights.ARTIST_WEIGHT
import com.stash.core.data.radio.intelligence.RadioLearningWeights.GLOBAL_WEIGHT
import com.stash.core.data.radio.intelligence.RadioLearningWeights.SONG_WEIGHT
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ln

/**
 * What the whole app knows about the listener — the global profile the design asks every station
 * to be able to share — read out of the one history every feature already records (plays, skips,
 * likes; see [RadioHistoryRepository]) and kept as a cached summary so the history is not re-read
 * on every song change (the design's "resúmenes, not full scans").
 *
 * The scale matches the session profile's ([RadioLearningWeights]): a heavily played artist lands
 * around 5-6, a liked song around 2-3, an artist the listener keeps skipping early goes a little
 * negative. [analyze] combines the two profiles the way the station's learning mode asks: an
 * INDEPENDENT station leans on its own lessons only; a GLOBAL one takes both, its own still first.
 */
@Singleton
class RadioPreferenceAnalyzer @Inject constructor(
    private val history: RadioHistoryRepository,
) {

    /** The cached global summary. Null when nothing has been read yet. */
    data class GlobalProfile(
        val artistScores: Map<String, Double>,
        val songScores: Map<String, Double>,
        val likedSongKeys: Set<String>,
        val computedAt: Long,
    )

    /** The two profiles one station ranks with, already combined per its mode. */
    data class CombinedProfile(
        val artistScores: Map<String, Double>,
        val songScores: Map<String, Double>,
        val knownArtists: Set<String>,
        val likedSongKeys: Set<String>,
        /** The global profile's strongest artists, for the reasons the recommender writes. */
        val topArtists: List<String>,
    )

    @Volatile
    private var cache: GlobalProfile? = null

    /** Test seam: the clock. */
    internal var now: () -> Long = System::currentTimeMillis

    /** The design's 0-100 view, for whatever surface wants to show "how much" (the UI later). */
    fun toHundred(score: Double): Int =
        (((score / RadioLearningWeights.SCORE_CEIL).coerceIn(0.0, 1.0)) * 100).toInt()

    /** Reads the global profile, from the cache while it is fresh ([CACHE_TTL_MS]). */
    suspend fun globalProfile(): GlobalProfile {
        cache?.let { if (now() - it.computedAt < CACHE_TTL_MS) return it }
        val since = now() - HISTORY_WINDOW_MS
        val playsByArtist = history.globalArtistPlays(since).associate { it.artistKey to it.plays }
        val playsBySong = history.globalSongPlays(since).associate { it.songKey to it.plays }
        val liked = history.globalLikedSongs()
        val likedArtists = liked.mapNotNull { it.artistKey.takeIf { k -> k.isNotBlank() } }.toSet()
        val skipped = history.globalEarlySkippedArtists(since, EARLY_SKIP_MS).associate { it.artistKey to it.plays }
        val taste = history.tasteArtistKeys()

        val artistScores = HashMap<String, Double>()
        for ((artist, plays) in playsByArtist) {
            artistScores[artistAffinityKey(artist)] = artistScores[artistAffinityKey(artist)].default(0.0) +
                PLAY_SCALE * ln(1.0 + plays)
        }
        for (artist in likedArtists) {
            artistScores[artistAffinityKey(artist)] = artistScores[artistAffinityKey(artist)].default(0.0) + LIKE_BONUS
        }
        for (artist in taste) {
            artistScores[artist] = artistScores[artist].default(0.0) + TASTE_BONUS
        }
        for ((artist, skips) in skipped) {
            val key = artistAffinityKey(artist)
            artistScores[key] = (artistScores[key] ?: 0.0) - SKIP_SCALE * ln(1.0 + skips)
        }

        val songScores = HashMap<String, Double>()
        for ((song, plays) in playsBySong) {
            songScores[song] = PLAY_SCALE * ln(1.0 + plays) / 2.0
        }
        for (row in liked) {
            if (row.songKey.isBlank()) continue
            songScores[row.songKey] = (songScores[row.songKey] ?: 0.0) + LIKE_BONUS
        }

        val profile = GlobalProfile(
            artistScores = artistScores,
            songScores = songScores,
            likedSongKeys = liked.map { it.songKey }.filter { it.isNotBlank() }.toSet(),
            computedAt = now(),
        )
        cache = profile
        return profile
    }

    /** Throws the cached summary away: a like (or a Settings wipe) changes what it said. */
    fun invalidateGlobal() {
        cache = null
    }

    /**
     * Combines the live [session] profile with the global one the way [mode] asks. An OFF station
     * gets nothing back here — it does not rank.
     */
    suspend fun analyze(session: RadioLearningManager.SessionProfile?, mode: RadioLearningMode): CombinedProfile? {
        when (mode) {
            RadioLearningMode.OFF -> return null
            RadioLearningMode.INDEPENDENT -> {
                val profile = session ?: return emptyCombined()
                return combined(artist = profile.artistScores, song = profile.songScores, global = null, session = profile)
            }
            RadioLearningMode.GLOBAL -> {
                val global = globalProfile()
                val profile = session
                return combined(
                    artist = profile?.artistScores ?: emptyMap(),
                    song = profile?.songScores ?: emptyMap(),
                    global = global,
                    session = profile,
                )
            }
        }
    }

    private fun emptyCombined() = CombinedProfile(
        artistScores = emptyMap(), songScores = emptyMap(), knownArtists = emptySet(),
        likedSongKeys = emptySet(), topArtists = emptyList(),
    )

    private fun combined(
        artist: Map<String, Double>,
        song: Map<String, Double>,
        global: GlobalProfile?,
        session: RadioLearningManager.SessionProfile?,
    ): CombinedProfile {
        val outArtist = HashMap<String, Double>()
        val outSong = HashMap<String, Double>()
        for ((k, v) in artist) outArtist[k] = (outArtist[k] ?: 0.0) + v * ARTIST_WEIGHT
        for ((k, v) in song) outSong[k] = (outSong[k] ?: 0.0) + v * SONG_WEIGHT
        if (global != null) {
            for ((k, v) in global.artistScores) outArtist[k] = (outArtist[k] ?: 0.0) + v * ARTIST_WEIGHT * GLOBAL_WEIGHT
            for ((k, v) in global.songScores) outSong[k] = (outSong[k] ?: 0.0) + v * SONG_WEIGHT * GLOBAL_WEIGHT
        }
        val liked = (global?.likedSongKeys ?: emptySet()) + (session?.likedSongs ?: emptySet())
        val known = outArtist.filterValues { it >= RadioLearningWeights.KNOWN_THRESHOLD }.keys
        val top = outArtist.entries
            .sortedByDescending { it.value }
            .map { it.key }
            .take(TOP_ARTISTS)
        return CombinedProfile(
            artistScores = outArtist,
            songScores = outSong,
            knownArtists = known + (session?.playedSongs?.map { it.substringBefore('|') }?.toSet() ?: emptySet()),
            likedSongKeys = liked,
            topArtists = top,
        )
    }

    /** The session's key fold, applied to a history row's own artist words. */
    private fun artistAffinityKey(artist: String): String = history.artistAffinityKey(artist)

    private fun Double?.default(value: Double): Double = this ?: value

    companion object {
        /** The summary is re-read at most this often (the design's cache over the full history). */
        const val CACHE_TTL_MS = 10L * 60 * 1000

        /** How far back the global profile looks (the design: a window, not the whole history). */
        const val HISTORY_WINDOW_MS = 90L * 24 * 60 * 60 * 1000

        /** What counts as an early skip, shared with the rest of the app (Freshness.EARLY_SKIP_MS). */
        const val EARLY_SKIP_MS = 30_000L

        const val PLAY_SCALE = 1.2
        const val LIKE_BONUS = 2.0
        const val TASTE_BONUS = 0.5
        const val SKIP_SCALE = 0.5
        const val TOP_ARTISTS = 5
    }
}
