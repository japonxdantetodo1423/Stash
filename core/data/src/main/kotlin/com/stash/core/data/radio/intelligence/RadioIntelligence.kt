package com.stash.core.data.radio.intelligence

/**
 * The Smart Radio's own words. Pure Kotlin: no Android, no player, no database — everything here is
 * decided by [com.stash.core.data.radio.intelligence] and only applied elsewhere.
 *
 * Design (conversations 2026-12-14 and 2026-12-15, "Stash Smart Radio", correction 2026-12-19):
 * - A station's engine (Stash v2, Classic, YouTube Music) still provides the candidates; Stash
 *   learns from the listener and *re-ranks* them. The engines collaborate, none is replaced.
 * - The dynamic queue updates only the future: what already played, the song playing and the song
 *   the player is already lining up (crossfade, prefetch) are never touched.
 * - THREE learning profiles, combinable per radio (the design's section 2): the app's GLOBAL
 *   profile, a SHARED profile the contributing radios hold in common, and each radio's OWN
 *   profile. A radio decides independently which to consult and which to contribute to — never
 *   an exclusive pick among them.
 */

/**
 * How a station learns. `OFF` is the radio exactly as it was: the engine's order, no re-ranking.
 * `INDEPENDENT` is one radio learning on its own; `GLOBAL` shares what the whole app knows
 * (the global profile) and what it learns goes back to it.
 *
 * `key` is what the preference and the session rows store, so it must never be renamed. The mode
 * is now a COMPATIBILITY SUMMARY of the finer [RadioProfilePolicy]: it keeps every stored row and
 * every old build's reading of it true, while the policy is what actually combines.
 */
enum class RadioLearningMode(val key: String) {
    OFF("off"),
    INDEPENDENT("independent"),
    GLOBAL("global");

    companion object {
        fun fromKey(key: String?): RadioLearningMode? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Which of the three learning profiles a station touches. The design's section 2: the GLOBAL
 * profile (Stash's general knowledge, read from the history the app already records), the SHARED
 * profile (what every radio that opts in holds in common), and a radio's OWN profile (its session).
 *
 * The five switches are INDEPENDENT and combinable: a radio may consult the global profile and
 * its own while contributing to the shared one; another may contribute to nothing yet still
 * consult everything the user authorized. Isolation is about contributing, never about reading:
 * a radio that shares nothing can still draw on what it was allowed to.
 */
enum class RadioProfileScope(val key: String) {
    /** The radio's own learning (its live session profile). */
    OWN("own"),

    /** The profile every contributing radio holds in common. */
    SHARED("shared"),

    /** Stash's general knowledge: the app's own history, plus the global inferences radios added. */
    GLOBAL("global"),
}

data class RadioProfilePolicy(
    /** Learn and consult this radio's own profile. Off only with learning fully off. */
    val consultOwn: Boolean = true,
    /** Draw on the shared profile when ranking. */
    val consultShared: Boolean = false,
    /** Draw on the global profile when ranking. */
    val consultGlobal: Boolean = false,
    /** What this radio learns joins the shared profile. */
    val contributeShared: Boolean = false,
    /** What this radio learns joins the global profile (when the user allows it). */
    val contributeGlobal: Boolean = false,
) {
    val consultsAnything: Boolean get() = consultOwn || consultShared || consultGlobal
    val contributesAnywhere: Boolean get() = contributeShared || contributeGlobal

    /** The compatibility summary the preference and the session rows store. */
    fun mode(): RadioLearningMode = when {
        !consultsAnything -> RadioLearningMode.OFF
        consultGlobal -> RadioLearningMode.GLOBAL
        else -> RadioLearningMode.INDEPENDENT
    }

    /** The stored form: five 1/0 digits, own/shared-consult/global-consult/shared-give/global-give. */
    fun encode(): String = listOf(consultOwn, consultShared, consultGlobal, contributeShared, contributeGlobal)
        .joinToString(separator = "") { if (it) "1" else "0" }

    override fun toString(): String = encode()

    companion object {
        /** The policy a stored [mode] reads as, for rows written before the policy existed. */
        fun of(mode: RadioLearningMode): RadioProfilePolicy = when (mode) {
            RadioLearningMode.OFF -> RadioProfilePolicy(consultOwn = false)
            RadioLearningMode.INDEPENDENT -> RadioProfilePolicy()
            RadioLearningMode.GLOBAL -> RadioProfilePolicy(consultGlobal = true, contributeGlobal = true)
        }

        /** Reads [stored] back; anything unreadable falls back to the mode's own policy. */
        fun parse(stored: String?, mode: RadioLearningMode): RadioProfilePolicy {
            if (stored == null || stored.length != 5 || stored.any { it !in "01" }) return of(mode)
            return RadioProfilePolicy(
                consultOwn = stored[0] == '1',
                consultShared = stored[1] == '1',
                consultGlobal = stored[2] == '1',
                contributeShared = stored[3] == '1',
                contributeGlobal = stored[4] == '1',
            )
        }
    }
}

/**
 * How many songs the station keeps queued ahead. The station OPENS with this many (or as many as
 * the engine found) and refills up to it while it plays; `UNLIMITED` keeps growing as the queue
 * drains, exactly as stations always have.
 */
enum class RadioQueueSizeMode(val key: String, val initial: Int) {
    FIFTY("50", 50),
    SEVENTY_FIVE("75", 75),
    HUNDRED("100", 100),
    UNLIMITED("unlimited", Int.MAX_VALUE);

    companion object {
        fun fromKey(key: String?): RadioQueueSizeMode? = entries.firstOrNull { it.key == key }
    }
}

/**
 * The balance between songs the listener already knows and songs to discover (design: five levels,
 * 100/0, 75/25, 50/50, 25/75, 0/100). [knownTarget] is the share of KNOWN songs the queue aims at;
 * the planner nudges the future region toward it without ever hard-filtering a side away.
 */
enum class RadioDiscoveryLevel(val key: String, val knownTarget: Double) {
    ONLY_KNOWN("known", 1.0),
    MOSTLY_KNOWN("mostly_known", 0.75),
    BALANCED("balanced", 0.5),
    MOSTLY_DISCOVERY("mostly_discovery", 0.25),
    FULL_DISCOVERY("discovery", 0.0);

    companion object {
        fun fromKey(key: String?): RadioDiscoveryLevel? = entries.firstOrNull { it.key == key }
    }
}

/**
 * One station's Smart Radio configuration, read once when the station starts (a per-radio choice).
 * [policy] is the three profiles' combination for this radio; [learningMode] is its compatibility
 * summary, kept for every stored row and every old read of it.
 */
data class SmartRadioConfig(
    val learningMode: RadioLearningMode = RadioLearningMode.INDEPENDENT,
    val policy: RadioProfilePolicy = RadioProfilePolicy.of(RadioLearningMode.INDEPENDENT),
    val queueSize: RadioQueueSizeMode = RadioQueueSizeMode.UNLIMITED,
    val discovery: RadioDiscoveryLevel = RadioDiscoveryLevel.BALANCED,
) {
    val learns: Boolean get() = learningMode != RadioLearningMode.OFF

    companion object {
        val Off = SmartRadioConfig(
            learningMode = RadioLearningMode.OFF,
            policy = RadioProfilePolicy.of(RadioLearningMode.OFF),
        )
    }
}

/**
 * What one interaction with a song teaches. The weights live in [RadioLearningWeights]; the
 * manager applies them, these only say what happened.
 *
 * `positionRatio` (0..1) is how far into the song the listener was when they left it; used to tell
 * an early skip (a verdict) from a late one (they basically heard it).
 */
sealed interface RadioInteraction {
    val trackId: Long
    val artistKey: String
    val songKey: String

    /** The song played to (near) its end: the strongest ordinary positive. */
    data class Played(override val trackId: Long, override val artistKey: String, override val songKey: String) : RadioInteraction

    /** The listener left the song early. Late skips (positionRatio near 1) count barely at all. */
    data class Skipped(
        override val trackId: Long,
        override val artistKey: String,
        override val songKey: String,
        val positionRatio: Float,
    ) : RadioInteraction

    /** The heart: a like, anywhere in the app, weighs more than a simple play. */
    data class Liked(override val trackId: Long, override val artistKey: String, override val songKey: String) : RadioInteraction

    /** The like taken back: reverts what [Liked] taught (never below neutral). */
    data class Unliked(override val trackId: Long, override val artistKey: String, override val songKey: String) : RadioInteraction

    /** The same song heard again on purpose (repeat-one, or back to it): interest grows per repetition. */
    data class Repeated(override val trackId: Long, override val artistKey: String, override val songKey: String) : RadioInteraction

    /** The listener went BACK to a song: they wanted it again, a mild positive for it. */
    data class ReturnedTo(override val trackId: Long, override val artistKey: String, override val songKey: String) : RadioInteraction
}

/**
 * How much each interaction moves a song's (and its artist's) score. Chosen so no single skip can
 * sink an artist (design: "learning that doesn't over-react to skips") and a like outweighs
 * several plays (design: "a like is a stronger signal than a simple play").
 */
object RadioLearningWeights {
    const val PLAYED_ARTIST = 1.0
    const val PLAYED_SONG = 0.5

    /** The first skip costs this; each later skip a bit more, but the total is capped. */
    const val SKIP_ARTIST = -0.35
    const val SKIP_SONG = -0.25

    /** A skip this late in the song is "finished listening, moving on", not a verdict (matches the early-skip cut). */
    const val LATE_SKIP_RATIO = 0.7f
    const val LATE_SKIP_ARTIST = -0.05
    const val LATE_SKIP_SONG = -0.05

    const val LIKE_ARTIST = 3.0
    const val LIKE_SONG = 2.0
    const val UNLIKE_ARTIST = -2.0
    const val UNLIKE_SONG = -1.5

    /** Repetitions grow progressively: the n-th repetition of the same song adds this much. */
    const val REPEAT_BASE = 0.6
    const val REPEAT_STEP = 0.4
    const val REPEAT_CAP = 2.2

    const val RETURNED_ARTIST = 0.5
    const val RETURNED_SONG = 0.5

    /** How much the engine's own order still counts, next to the learned profile. */
    const val ENGINE_ORDER_WEIGHT = 1.5

    /** A song heard recently (any queue) plays a little cooler: stations should not repeat. */
    const val RECENT_HEARD_PENALTY = -0.8

    /** An artist the listener skipped early in this same station plays much cooler. */
    const val SESSION_EARLY_SKIP_ARTIST = -2.5
    const val SESSION_EARLY_SKIP_SONG = -2.0

    /** How strongly the artist's affinity counts next to the song's own. */
    const val ARTIST_WEIGHT = 2.0
    const val SONG_WEIGHT = 1.0
    const val GLOBAL_WEIGHT = 1.0

    /** The shared profile's voice, between the radio's own and the global one's. */
    const val SHARED_WEIGHT = 0.9

    /** The album dimension's voice (the design's affinity per album; fed by likes, which know the album). */
    const val ALBUM_WEIGHT = 0.5

    /** Diversity: how much an artist is held back while its previous pick is still next to it. */
    const val ARTIST_SPACING_PENALTY = 1.2
    const val ARTIST_WINDOW = 3

    /** How hard the planner steers the known/unknown mix toward the discovery level (per song off-target). */
    const val DISCOVERY_STEER = 0.06

    /** Scores are clamped to this range before ranking (keeps one noisy signal from owning the queue). */
    const val SCORE_FLOOR = -10.0
    const val SCORE_CEIL = 10.0

    /** The score an artist/song must reach before the queue counts it as "known" for the discovery mix. */
    const val KNOWN_THRESHOLD = 0.35

    fun repeatGain(repetitions: Int): Double =
        (REPEAT_BASE + (repetitions - 1) * REPEAT_STEP).coerceAtMost(REPEAT_CAP)

    // ── Recommend more / less (design section 10) ─────────────────────

    /** A deliberate "recommend more": the song's artist and its own pull strengthen. */
    const val FEEDBACK_MORE_ARTIST = 1.5
    const val FEEDBACK_MORE_SONG = 1.0

    /** A deliberate "recommend less": the song cools clearly; its ARTIST barely (one song is not the artist). */
    const val FEEDBACK_LESS_SONG = -1.2
    const val FEEDBACK_LESS_ARTIST = -0.5

    /** Confidence a "less" carries when the evidence about WHY is thin (the design's conservative deduction). */
    const val FEEDBACK_LESS_CONFIDENCE_LOW = 0.35
    const val FEEDBACK_CONFIDENCE = 0.9

    /** One rating of a whole radio moves a profile no further than this (never a radical change). */
    const val RATING_GAIN_MAX = 1.5

    /** Unlimited stations refill the future back up to this many songs on every grow. */
    const val UNLIMITED_FILL_TARGET = 50
}

/**
 * Why a song was queued, in one line the UI can show under its row ("Near Slowdive, which you
 * keep coming back to"). Kept as plain words so it survives the database round-trip unchanged.
 */
data class SongReason(val kind: Kind, val detail: String? = null) {
    enum class Kind {
        /** The seed the station was asked for. */
        SEED,

        /** An artist the profile says the listener likes. */
        ARTIST_YOU_LIKE,

        /** A song the profile says the listener likes. */
        SONG_YOU_LIKE,

        /** Something new, near what the listener likes. */
        NEW_NEAR_TASTE,

        /** Nothing special learned; the engine's own pick, kept. */
        STATION_PICK,
    }

    /** The stored form: `kind|detail`. [parse] reads exactly this back. */
    fun encode(): String = kind.name + "|" + (detail ?: "")

    override fun toString(): String = encode() + " (${kind})"

    companion object {
        fun parse(stored: String): SongReason {
            val cut = stored.indexOf('|')
            val kind = runCatching { Kind.valueOf(stored.substringBefore('|')) }.getOrDefault(Kind.STATION_PICK)
            val detail = if (cut >= 0 && cut + 1 <= stored.length) stored.substring(cut + 1) else ""
            return SongReason(kind, detail.takeIf { it.isNotBlank() })
        }
    }
}

/**
 * What the player saw happen to a song, in the player's own words (ids and titles; the engine
 * folds the profile keys itself), so [com.stash.core.media.PlayerRepositoryImpl] can report
 * without knowing anything about artists-as-keys or songs-as-keys.
 */
enum class RadioObservation {
    /** The song reached its end on its own (an auto-advance). */
    PLAYED,

    /** The listener left the song early — [positionRatio] says how early. */
    SKIPPED,

    /** The same song again (repeat, or its next copy). */
    REPEATED,

    /** The listener went BACK to a song: they wanted it again. */
    RETURNED_TO,
}
