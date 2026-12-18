package com.stash.core.data.radio.intelligence

import com.stash.core.data.radio.intelligence.RadioLearningWeights.ARTIST_WEIGHT
import com.stash.core.data.radio.intelligence.RadioLearningWeights.GLOBAL_WEIGHT
import com.stash.core.data.radio.intelligence.RadioLearningWeights.SHARED_WEIGHT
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
 * The global profile now also carries the GLOBAL inferences the contributing radios added
 * ([RadioProfiles]), and [analyze] combines the THREE profiles the way the station's policy asks:
 * its own first, then the shared one's voice ([RadioLearningWeights.SHARED_WEIGHT]), then the
 * global one's ([RadioLearningWeights.GLOBAL_WEIGHT]). Each switch is independent — a radio that
 * consults nothing ranks nothing; one that consults everything ranks with all three.
 */
@Singleton
class RadioPreferenceAnalyzer @Inject constructor(
    private val history: RadioHistoryRepository,
    private val profiles: RadioProfiles = MemoryRadioProfiles(),
) {

    /** The cached global summary. Null when nothing has been read yet. */
    data class GlobalProfile(
        val artistScores: Map<String, Double>,
        val songScores: Map<String, Double>,
        val likedSongKeys: Set<String>,
        val computedAt: Long,
    )

    /** The profiles one station ranks with, already combined per its policy. */
    data class CombinedProfile(
        val artistScores: Map<String, Double>,
        val songScores: Map<String, Double>,
        val knownArtists: Set<String>,
        val likedSongKeys: Set<String>,
        /** The combined profile's strongest artists, for the reasons the recommender writes. */
        val topArtists: List<String>,
        /** The album dimension (design §5): `artist|album` keys, fed by likes, which know the album. */
        val albumScores: Map<String, Double> = emptyMap(),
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

        // The global inferences the contributing radios added (design §2): the same affinity keys,
        // added on top of the history's own voice. Rebuildable from the store's original events.
        val inferred = profiles.scores(RadioProfileScope.GLOBAL)
        for ((key, value) in inferred.artists) {
            artistScores[key] = (artistScores[key] ?: 0.0) + value
        }
        for ((key, value) in inferred.songs) {
            songScores[key] = (songScores[key] ?: 0.0) + value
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
     * Combines the live [session] profile with the shared and global ones the way [config]'s
     * policy asks. A radio whose policy consults nothing gets nothing back here — it does not rank.
     */
    suspend fun analyze(session: RadioLearningManager.SessionProfile?, config: SmartRadioConfig): CombinedProfile? {
        val policy = config.policy
        if (!policy.consultsAnything) return null
        val own = policy.consultOwn
        val shared = if (policy.consultShared) profiles.scores(RadioProfileScope.SHARED) else ProfileScores.Empty
        val global = if (policy.consultGlobal) globalProfile() else null
        if (!own && shared.isEmpty && global == null) return emptyCombined()
        return combined(
            artist = if (own) session?.artistScores ?: emptyMap() else emptyMap(),
            song = if (own) session?.songScores ?: emptyMap() else emptyMap(),
            album = if (own) session?.albumScores ?: emptyMap() else emptyMap(),
            shared = shared,
            global = global,
            session = if (own) session else null,
        )
    }

    private fun emptyCombined() = CombinedProfile(
        artistScores = emptyMap(), songScores = emptyMap(), knownArtists = emptySet(),
        likedSongKeys = emptySet(), topArtists = emptyList(),
    )

    private fun combined(
        artist: Map<String, Double>,
        song: Map<String, Double>,
        album: Map<String, Double>,
        shared: ProfileScores,
        global: GlobalProfile?,
        session: RadioLearningManager.SessionProfile?,
    ): CombinedProfile {
        val outArtist = HashMap<String, Double>()
        val outSong = HashMap<String, Double>()
        val outAlbum = HashMap<String, Double>()
        for ((k, v) in artist) outArtist[k] = (outArtist[k] ?: 0.0) + v * ARTIST_WEIGHT
        for ((k, v) in song) outSong[k] = (outSong[k] ?: 0.0) + v * SONG_WEIGHT
        for ((k, v) in album) outAlbum[k] = (outAlbum[k] ?: 0.0) + v
        if (!shared.isEmpty) {
            for ((k, v) in shared.artists) outArtist[k] = (outArtist[k] ?: 0.0) + v * ARTIST_WEIGHT * SHARED_WEIGHT
            for ((k, v) in shared.songs) outSong[k] = (outSong[k] ?: 0.0) + v * SONG_WEIGHT * SHARED_WEIGHT
        }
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
            albumScores = outAlbum,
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
