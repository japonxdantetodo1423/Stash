package com.stash.core.data.radio.intelligence

import com.stash.core.data.db.dao.RadioIntelligenceDao
import com.stash.core.data.radio.RadioEngineId
import com.stash.core.data.radio.RadioEngines
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The learning sources (design §3): every integration the Smart Radio may draw on, each with its
 * three capabilities kept SEPARATE — what a source can teach (KNOWLEDGE), whether it offers
 * candidates to queue (CANDIDATES) and whether it can play music itself (PLAYBACK). A source's
 * availability and its capabilities never blur: a connected source with an empty catalog is
 * Conectada + Sin datos disponibles, not "off".
 *
 * Only sources that really exist in this app are listed — no invented integrations: the library,
 * downloads, likes, listening history, Spotify, YouTube Music, SoundCloud, Last.fm and
 * ListenBrainz. Compatible and authorized sources start ON; each one can be switched off alone.
 */
enum class RadioSourceCapability { KNOWLEDGE, CANDIDATES, PLAYBACK }

/** The design's six UI states, never conflated with the capabilities. */
enum class RadioSourceStatus { CONNECTED, DISCONNECTED, NO_PERMISSIONS, NO_DATA, SYNC_ERROR, UNSUPPORTED }

enum class RadioLearningSourceId(val key: String, val capabilities: Set<RadioSourceCapability>) {
    LOCAL_LIBRARY("local_library", setOf(RadioSourceCapability.KNOWLEDGE, RadioSourceCapability.CANDIDATES, RadioSourceCapability.PLAYBACK)),
    DOWNLOADS("downloads", setOf(RadioSourceCapability.KNOWLEDGE, RadioSourceCapability.CANDIDATES, RadioSourceCapability.PLAYBACK)),
    LIKES("likes", setOf(RadioSourceCapability.KNOWLEDGE)),
    LISTENING_HISTORY("listening_history", setOf(RadioSourceCapability.KNOWLEDGE)),
    SPOTIFY("spotify", setOf(RadioSourceCapability.KNOWLEDGE, RadioSourceCapability.CANDIDATES)),
    YOUTUBE_MUSIC("youtube_music", setOf(RadioSourceCapability.KNOWLEDGE, RadioSourceCapability.CANDIDATES)),
    SOUNDCLOUD("soundcloud", setOf(RadioSourceCapability.KNOWLEDGE, RadioSourceCapability.CANDIDATES, RadioSourceCapability.PLAYBACK)),
    LASTFM("lastfm", setOf(RadioSourceCapability.KNOWLEDGE, RadioSourceCapability.CANDIDATES)),
    LISTENBRAINZ("listenbrainz", setOf(RadioSourceCapability.KNOWLEDGE)),
}

/** One source as the UI shows it: its identity, its capabilities, its state and its switch. */
data class RadioLearningSource(
    val id: RadioLearningSourceId,
    val label: String,
    val capabilities: Set<RadioSourceCapability>,
    val status: RadioSourceStatus,
    val enabled: Boolean,
)

/**
 * Computes each source's state from the app's own data — the same tables the global profile reads
 * ([RadioIntelligenceDao]) and the engines actually bound — and keeps each source's switch in
 * [RadioProfiles]. The counts are cached briefly; a switch flip is written straight through.
 */
@Singleton
class RadioSourceManager @Inject constructor(
    private val dao: RadioIntelligenceDao,
    private val profiles: RadioProfiles,
    /** Null in hand-built tests; when present, a missing engine binding reads as No compatible. */
    private val engines: RadioEngines? = null,
) {

    internal var now: () -> Long = System::currentTimeMillis

    @Volatile
    private var cache: Pair<Long, List<RadioLearningSource>>? = null

    suspend fun sources(): List<RadioLearningSource> {
        cache?.let { (at, list) -> if (now() - at < CACHE_TTL_MS) return list }
        val flags = profiles.sourceFlags()
        val boundEngineIds = engines?.let { runCatching { it.all().map { engine -> engine.id } }.getOrDefault(emptyList()) } ?: emptyList()
        val library = dao.libraryTrackCount()
        val downloads = dao.downloadedTrackCount()
        val likes = dao.likedTrackCount()
        val listens = dao.localListenCount()
        val spotifyRows = dao.spotifyRowTrackCount()
        val ytScrobbles = dao.ytScrobbledCount()
        val soundcloudRows = dao.soundcloudTrackCount()
        val lastfmScrobbles = dao.lastfmScrobbledCount()
        val listenBrainzSubmissions = dao.listenBrainzCount()
        val list = RadioLearningSourceId.entries.map { id ->
            RadioLearningSource(
                id = id,
                label = id.defaultLabel,
                capabilities = id.capabilities,
                status = statusOf(id, boundEngineIds, library, downloads, likes, listens, spotifyRows, ytScrobbles, soundcloudRows, lastfmScrobbles, listenBrainzSubmissions),
                enabled = flags[id.key] ?: true,
            )
        }
        cache = now() to list
        return list
    }

    /** Drops the cached list so a status recomputes on the next read. */
    fun invalidate() {
        cache = null
    }

    suspend fun setEnabled(id: RadioLearningSourceId, enabled: Boolean) {
        profiles.setSourceEnabled(id.key, enabled)
        invalidate()
    }

    suspend fun isEnabled(id: RadioLearningSourceId): Boolean = profiles.isSourceEnabled(id.key)

    private fun statusOf(
        id: RadioLearningSourceId,
        boundEngineIds: List<RadioEngineId>,
        library: Int,
        downloads: Int,
        likes: Int,
        listens: Int,
        spotifyRows: Int,
        ytScrobbles: Int,
        soundcloudRows: Int,
        lastfmScrobbles: Int,
        listenBrainzSubmissions: Int,
    ): RadioSourceStatus = when (id) {
        RadioLearningSourceId.LOCAL_LIBRARY -> if (library > 0) RadioSourceStatus.CONNECTED else RadioSourceStatus.NO_DATA
        RadioLearningSourceId.DOWNLOADS -> if (downloads > 0) RadioSourceStatus.CONNECTED else RadioSourceStatus.NO_DATA
        RadioLearningSourceId.LIKES -> if (likes > 0) RadioSourceStatus.CONNECTED else RadioSourceStatus.NO_DATA
        RadioLearningSourceId.LISTENING_HISTORY -> if (listens > 0) RadioSourceStatus.CONNECTED else RadioSourceStatus.NO_DATA
        RadioLearningSourceId.SPOTIFY -> if (spotifyRows > 0) RadioSourceStatus.CONNECTED else RadioSourceStatus.DISCONNECTED
        RadioLearningSourceId.YOUTUBE_MUSIC -> when {
            RadioEngineId.YOUTUBE_MUSIC !in boundEngineIds -> RadioSourceStatus.UNSUPPORTED
            ytScrobbles > 0 -> RadioSourceStatus.CONNECTED
            else -> RadioSourceStatus.DISCONNECTED
        }
        RadioLearningSourceId.SOUNDCLOUD -> if (soundcloudRows > 0) RadioSourceStatus.CONNECTED else RadioSourceStatus.DISCONNECTED
        RadioLearningSourceId.LASTFM -> if (lastfmScrobbles > 0) RadioSourceStatus.CONNECTED else RadioSourceStatus.DISCONNECTED
        RadioLearningSourceId.LISTENBRAINZ -> if (listenBrainzSubmissions > 0) RadioSourceStatus.CONNECTED else RadioSourceStatus.DISCONNECTED
    }

    companion object {
        /** The status counts are history reads; they change slowly, so one list serves 30 seconds. */
        const val CACHE_TTL_MS = 30_000L
    }
}

private val RadioLearningSourceId.defaultLabel: String
    get() = when (this) {
        RadioLearningSourceId.LOCAL_LIBRARY -> "Library"
        RadioLearningSourceId.DOWNLOADS -> "Downloads"
        RadioLearningSourceId.LIKES -> "Liked songs"
        RadioLearningSourceId.LISTENING_HISTORY -> "Listening history"
        RadioLearningSourceId.SPOTIFY -> "Spotify"
        RadioLearningSourceId.YOUTUBE_MUSIC -> "YouTube Music"
        RadioLearningSourceId.SOUNDCLOUD -> "SoundCloud"
        RadioLearningSourceId.LASTFM -> "Last.fm"
        RadioLearningSourceId.LISTENBRAINZ -> "ListenBrainz"
    }
