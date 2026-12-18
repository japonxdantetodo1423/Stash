package com.stash.core.data.radio.intelligence

/**
 * Musical identity between platforms (design section 4): when two records mean the same recording,
 * and when they mean two DIFFERENT versions of one song. ISRC is the authority where both sides
 * carry one; elsewhere the title's own words decide, because a remix, a live take, a remaster and
 * an acoustic cut are different recordings even under one title and one artist.
 *
 * Pure Kotlin, tested as such. Stash uses it so the same song found by two engines never queues
 * twice, and so an original never merges with its remix.
 */
object RadioIdentityResolver {

    /** The version words a title can carry, as the design lists them. */
    enum class VersionKind {
        ORIGINAL, REMIX, LIVE, REMASTER, ACOUSTIC, INSTRUMENTAL, EXTENDED, EDIT, DELUXE, KARAOKE, COVER, DEMO, OTHER,
    }

    /** One recording as the resolver sees it: the words it goes by, its ISRC when a platform gave one. */
    data class Recording(
        val title: String,
        val artist: String,
        val isrc: String? = null,
        val durationMs: Long = 0L,
    )

    private val VERSION_WORDS: Map<String, VersionKind> = mapOf(
        "remix" to VersionKind.REMIX, "remixes" to VersionKind.REMIX,
        "mix" to VersionKind.REMIX, "extended mix" to VersionKind.REMIX,
        "dub" to VersionKind.REMIX, "vip" to VersionKind.REMIX,
        "bootleg" to VersionKind.REMIX, "rework" to VersionKind.REMIX,
        "live" to VersionKind.LIVE, "en vivo" to VersionKind.LIVE,
        "remaster" to VersionKind.REMASTER, "remastered" to VersionKind.REMASTER,
        "2011 remaster" to VersionKind.REMASTER, "bonus track version" to VersionKind.REMASTER,
        "acoustic" to VersionKind.ACOUSTIC, "acustico" to VersionKind.ACOUSTIC,
        "unplugged" to VersionKind.ACOUSTIC,
        "instrumental" to VersionKind.INSTRUMENTAL,
        "extended" to VersionKind.EXTENDED, "extended version" to VersionKind.EXTENDED,
        "long version" to VersionKind.EXTENDED, "12\" version" to VersionKind.EXTENDED,
        "radio edit" to VersionKind.EDIT, "single version" to VersionKind.EDIT,
        "edit" to VersionKind.EDIT, "short version" to VersionKind.EDIT,
        "deluxe" to VersionKind.DELUXE, "deluxe edition" to VersionKind.DELUXE,
        "karaoke" to VersionKind.KARAOKE, "sing along" to VersionKind.KARAOKE,
        "cover" to VersionKind.COVER,
        "demo" to VersionKind.DEMO, "rehearsal" to VersionKind.DEMO,
        "alternative" to VersionKind.OTHER, "alternate" to VersionKind.OTHER,
        "version" to VersionKind.OTHER, "versión" to VersionKind.OTHER,
    )

    /** One title's version kind: the strongest version words it carries, else the original. */
    fun versionKindOf(title: String): VersionKind {
        val norm = normalize(title)
        var found: VersionKind = VersionKind.ORIGINAL
        var at = Int.MAX_VALUE
        for ((words, kind) in VERSION_WORDS) {
            val idx = norm.indexOf(words)
            if (idx >= 0 && (idx < at || (idx == at && words.length > 4))) {
                at = idx
                found = kind
            }
        }
        return found
    }

    /** The words one song goes by for matching: lower, accents folded, punctuation and noise words gone. */
    fun normalize(text: String): String = text
        .lowercase()
        .map { c ->
            when (c) {
                'á' -> 'a'; 'é' -> 'e'; 'í' -> 'i'; 'ó' -> 'o'; 'ú' -> 'u'; 'ü' -> 'u'; 'ñ' -> 'n'
                else -> c
            }
        }
        .joinToString(separator = "")
        .replace(Regex("[(\\[][^)\\]]*[)\\]]"), " ")
        .replace(Regex("[\\p{Punct}]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    /**
     * Whether [a] and [b] are the same recording. An ISRC both carry decides alone — that is what
     * it is for. Without one: the same normalized title, artist and version kind. A duration close
     * within three seconds lifts a near match; a duration far apart (sixty seconds or more) keeps
     * two otherwise-equal records apart, because a radio edit and an extended mix share their words.
     */
    fun sameRecording(a: Recording, b: Recording): Boolean {
        val aIsrc = a.isrc?.trim()?.uppercase()
        val bIsrc = b.isrc?.trim()?.uppercase()
        if (!aIsrc.isNullOrBlank() && !bIsrc.isNullOrBlank()) return aIsrc == bIsrc
        if (normalize(a.title) != normalize(b.title)) return false
        if (normalize(a.artist) != normalize(b.artist)) return false
        if (versionKindOf(a.title) != versionKindOf(b.title)) return false
        val da = a.durationMs
        val db = b.durationMs
        if (da > 0 && db > 0) {
            val gap = Math.abs(da - db)
            if (gap <= 3_000L) return true
            if (gap >= 60_000L) return false
            // Between: the words alone decide, which they already did above.
        }
        return true
    }

    /**
     * The queue key one candidate carries while a station runs: an ISRC when there is one, else the
     * words plus the version kind — so "the same song from two sources" collapses, and "the same
     * song, another version" never does.
     */
    fun queueKey(recording: Recording): String {
        val isrc = recording.isrc?.trim()?.uppercase()
        if (!isrc.isNullOrBlank()) return "isrc:$isrc"
        return "words:${normalize(recording.artist)}|${normalize(recording.title)}|${versionKindOf(recording.title)}"
    }
}
