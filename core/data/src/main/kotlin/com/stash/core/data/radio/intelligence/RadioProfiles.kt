package com.stash.core.data.radio.intelligence

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The Smart Radio's persistent learning memory (design §2, §11, §13): the SHARED and GLOBAL
 * inference profiles, the event log they were built from, the listener's deliberate feedback and
 * its reversals, the radio ratings, the change log the privacy screen reads, and the per-source
 * enabled flags. Everything here is REBUILDABLE: the inferences are summaries, the events are the
 * originals, and [RadioProfiles.rebuild] replays the originals when a summary is thrown away.
 *
 * Deleting learning NEVER deletes the original listening history, the likes or the downloads —
 * those are the app's own records ([com.stash.core.data.db.entity.ListeningEventEntity] and the
 * like columns), and this store does not touch them.
 */

/** The scopes the privacy screen can delete (design §13). */
enum class RadioDeleteScope {
    /** The most recent station's own rows (its session, interactions and reasons, in the DB). */
    THIS_STATION,

    /** The shared profile's inferences and its events. */
    SHARED_PROFILE,

    /** The global profile's inferences and its events — never the listening history beneath it. */
    GLOBAL_PROFILE,

    /** What the connected sources contributed: their enabled flags reset, their inferences dropped. */
    CONNECTED_SOURCES,

    /** Every piece of Smart Radio learning, feedback, ratings and the change log. */
    EVERYTHING,
}

enum class RadioFeedbackDirection { MORE, LESS }

@Serializable
data class ProfilesState(
    val shared: ScopeState = ScopeState(),
    val global: ScopeState = ScopeState(),
    val events: List<RadioLearnEvent> = emptyList(),
    val feedback: List<RadioFeedbackEntry> = emptyList(),
    val ratings: List<RadioRating> = emptyList(),
    val changeLog: List<RadioChangeLogEntry> = emptyList(),
    val sourceFlags: Map<String, Boolean> = emptyMap(),
    val nextId: Long = 1,
)

@Serializable
data class ScopeState(
    val artists: Map<String, Double> = emptyMap(),
    val songs: Map<String, Double> = emptyMap(),
)

/** One original learning event: what a station learnt, from which interaction, at what confidence. */
@Serializable
data class RadioLearnEvent(
    val id: Long,
    val scope: String,
    val kind: String,
    val artistKey: String,
    val songKey: String?,
    val artistDelta: Double,
    val songDelta: Double,
    val reason: String,
    val confidence: Double,
    val sessionLabel: String?,
    val at: Long,
)

/** One deliberate "recommend more / less" from the listener, with what it moved and whether it was taken back. */
@Serializable
data class RadioFeedbackEntry(
    val id: Long,
    val direction: String,
    val artist: String,
    val title: String,
    val album: String? = null,
    /** The affinity keys the feedback moved, so a revert moves exactly what was moved. */
    val artistKey: String = "",
    val songKey: String = "",
    val artistDelta: Double,
    val songDelta: Double,
    val reason: String,
    val confidence: Double,
    val scopes: List<String>,
    val at: Long,
    val reverted: Boolean = false,
)

@Serializable
data class RadioRating(val sessionId: Long, val seedLabel: String, val liked: Boolean, val at: Long)

/** One user-visible change: feedback applied, a feedback taken back, a rating, a deletion, a rebuild. */
@Serializable
data class RadioChangeLogEntry(val id: Long, val what: String, val detail: String, val at: Long)

/** The scores one scope holds: artist keys and song keys to the profile's raw score. */
data class ProfileScores(val artists: Map<String, Double>, val songs: Map<String, Double>) {
    val isEmpty: Boolean get() = artists.isEmpty() && songs.isEmpty()

    companion object {
        val Empty = ProfileScores(emptyMap(), emptyMap())
    }
}

/**
 * The store behind the three profiles. Suspend everywhere: writers serialize through a mutex, so a
 * burst of player events cannot interleave two edits of the same state.
 */
interface RadioProfiles {
    /** Applies one interaction's lesson to [scope] and records the original event. */
    suspend fun learn(
        scope: RadioProfileScope,
        kind: String,
        artistKey: String,
        songKey: String?,
        artistDelta: Double,
        songDelta: Double,
        reason: String,
        confidence: Double,
        sessionLabel: String?,
        atMs: Long,
    )

    suspend fun scores(scope: RadioProfileScope): ProfileScores
    suspend fun events(limit: Int = 200): List<RadioLearnEvent>

    /** Replays the event log into the summaries; returns how many events were replayed. */
    suspend fun rebuild(): Int

    suspend fun addFeedback(entry: RadioFeedbackEntry): RadioFeedbackEntry
    suspend fun feedback(limit: Int = 100): List<RadioFeedbackEntry>

    /** Takes a feedback back: its deltas are reversed in the scopes it touched, and the entry is marked. */
    suspend fun revertFeedback(id: Long): Boolean

    suspend fun recordRating(rating: RadioRating)
    suspend fun ratings(): List<RadioRating>
    suspend fun hasRating(sessionId: Long): Boolean

    suspend fun changeLog(limit: Int = 100): List<RadioChangeLogEntry>

    /** Deletes by the privacy screen's scopes. [RadioDeleteScope.THIS_STATION] keys on the seed label. */
    suspend fun clear(scope: RadioDeleteScope, seedLabel: String? = null)

    suspend fun exportJson(): String

    suspend fun isSourceEnabled(sourceKey: String): Boolean
    suspend fun setSourceEnabled(sourceKey: String, enabled: Boolean)
    suspend fun sourceFlags(): Map<String, Boolean>
}

/** The JSON the export writes: everything this store holds, in one document. */
@Serializable
data class RadioExportDocument(
    val version: Int = 1,
    val exportedAt: Long,
    val state: ProfilesState,
)

internal val Context.smartRadioProfilesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "smart_radio_profiles",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

@Singleton
class DataStoreRadioProfiles @Inject constructor(
    @ApplicationContext private val context: Context,
) : RadioProfiles {

    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val stateKey = stringPreferencesKey("profiles_state")

    private suspend fun read(): ProfilesState = mutex.withLock { readUnlocked() }

    private suspend fun readUnlocked(): ProfilesState {
        val prefs = try {
            context.smartRadioProfilesDataStore.data.first()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return ProfilesState()
        }
        val blob = prefs[stateKey] ?: return ProfilesState()
        return runCatching { json.decodeFromString(ProfilesState.serializer(), blob) }.getOrElse { ProfilesState() }
    }

    private suspend fun editUnlocked(block: (ProfilesState) -> ProfilesState): ProfilesState {
        var after = ProfilesState()
        context.smartRadioProfilesDataStore.edit { prefs ->
            val current = prefs[stateKey]?.let { blob ->
                runCatching { json.decodeFromString(ProfilesState.serializer(), blob) }.getOrNull()
            } ?: ProfilesState()
            after = block(current)
            prefs[stateKey] = json.encodeToString(ProfilesState.serializer(), after)
        }
        return after
    }

    override suspend fun learn(
        scope: RadioProfileScope,
        kind: String,
        artistKey: String,
        songKey: String?,
        artistDelta: Double,
        songDelta: Double,
        reason: String,
        confidence: Double,
        sessionLabel: String?,
        atMs: Long,
    ) {
        mutex.withLock {
            editUnlocked { state ->
                val event = RadioLearnEvent(
                    id = state.nextId,
                    scope = scope.key,
                    kind = kind,
                    artistKey = artistKey,
                    songKey = songKey,
                    artistDelta = artistDelta,
                    songDelta = songDelta,
                    reason = reason,
                    confidence = confidence,
                    sessionLabel = sessionLabel,
                    at = atMs,
                )
                var next = state.copy(events = (state.events + event).takeLast(EVENT_CAP), nextId = state.nextId + 1)
                when (scope) {
                    RadioProfileScope.SHARED -> next = next.copy(
                        shared = next.shared.copy(
                            artists = next.shared.artists.plusAssignDelta(artistKey, artistDelta),
                            songs = if (songKey == null) next.shared.songs else next.shared.songs.plusAssignDelta(songKey, songDelta),
                        ),
                    )
                    RadioProfileScope.GLOBAL -> next = next.copy(
                        global = next.global.copy(
                            artists = next.global.artists.plusAssignDelta(artistKey, artistDelta),
                            songs = if (songKey == null) next.global.songs else next.global.songs.plusAssignDelta(songKey, songDelta),
                        ),
                    )
                    RadioProfileScope.OWN -> Unit // the own profile is the session's live one
                }
                next
            }
        }
    }

    override suspend fun scores(scope: RadioProfileScope): ProfileScores {
        val state = read()
        return when (scope) {
            RadioProfileScope.SHARED -> ProfileScores(state.shared.artists, state.shared.songs)
            RadioProfileScope.GLOBAL -> ProfileScores(state.global.artists, state.global.songs)
            RadioProfileScope.OWN -> ProfileScores.Empty // the own profile lives in the session
        }
    }

    override suspend fun events(limit: Int): List<RadioLearnEvent> = read().events.takeLast(limit).reversed()

    override suspend fun rebuild(): Int {
        val replayed = mutex.withLock {
            editUnlocked { state ->
                var shared = ScopeState()
                var global = ScopeState()
                for (event in state.events) {
                    when (event.scope) {
                        RadioProfileScope.SHARED.key -> shared = shared.replayFrom(event)
                        RadioProfileScope.GLOBAL.key -> global = global.replayFrom(event)
                    }
                }
                state.copy(shared = shared, global = global)
            }
            // The count is read back after the write: the log's length IS what was replayed.
            read().events.size
        }
        mutex.withLock {
            editUnlocked { state ->
                state.copy(
                    changeLog = (state.changeLog + RadioChangeLogEntry(
                        id = state.nextId,
                        what = "rebuild",
                        detail = "Los perfiles se reconstruyeron desde $replayed eventos originales",
                        at = System.currentTimeMillis(),
                    )).takeLast(CHANGELOG_CAP),
                    nextId = state.nextId + 1,
                )
            }
        }
        return replayed
    }

    override suspend fun addFeedback(entry: RadioFeedbackEntry): RadioFeedbackEntry = mutex.withLock {
        val stored = editUnlocked { state ->
            val withId = entry.copy(id = state.nextId)
            state.copy(
                feedback = (state.feedback + withId).takeLast(FEEDBACK_CAP),
                changeLog = (state.changeLog + RadioChangeLogEntry(
                    id = state.nextId,
                    what = "feedback",
                    detail = "${if (entry.direction == "MORE") "Recomendar más" else "Recomendar menos"}: ${entry.artist} — ${entry.title}",
                    at = entry.at,
                )).takeLast(CHANGELOG_CAP),
                nextId = state.nextId + 1,
            )
        }
        stored.feedback.last { it.id == stored.nextId - 1 }
    }

    override suspend fun feedback(limit: Int): List<RadioFeedbackEntry> = read().feedback.takeLast(limit).reversed()

    override suspend fun revertFeedback(id: Long): Boolean {
        val reverted = mutex.withLock {
            var did = false
            editUnlocked { state ->
                val entry = state.feedback.firstOrNull { it.id == id } ?: return@editUnlocked state
                if (entry.reverted) return@editUnlocked state
                did = true
                // The exact keys the feedback moved: stored on the entry (word-derived only for
                // entries written before the keys rode along).
                val artistKey = entry.artistKey.ifBlank { entry.artist.trim().lowercase() }
                val songKey = entry.songKey.ifBlank { entry.artist.trim().lowercase() + "|" + entry.title.trim().lowercase() }
                var next = state.copy(feedback = state.feedback.map { if (it.id == id) it.copy(reverted = true) else it })
                for (scopeKey in entry.scopes) {
                    val scope = RadioProfileScope.entries.firstOrNull { it.key == scopeKey } ?: continue
                    if (scope == RadioProfileScope.OWN) continue
                    val before = if (scope == RadioProfileScope.SHARED) next.shared else next.global
                    val after = before.copy(
                        artists = before.artists.plusAssignDelta(artistKey, -entry.artistDelta),
                        songs = before.songs.plusAssignDelta(songKey, -entry.songDelta),
                    )
                    next = if (scope == RadioProfileScope.SHARED) next.copy(shared = after) else next.copy(global = after)
                }
                next.copy(
                    changeLog = (next.changeLog + RadioChangeLogEntry(
                        id = next.nextId,
                        what = "revert",
                        detail = "Se revirtió el feedback #${entry.id} (${entry.artist} — ${entry.title})",
                        at = System.currentTimeMillis(),
                    )).takeLast(CHANGELOG_CAP),
                    nextId = next.nextId + 1,
                )
            }
            did
        }
        return reverted
    }

    override suspend fun recordRating(rating: RadioRating) {
        mutex.withLock {
            editUnlocked { state ->
                if (state.ratings.any { it.sessionId == rating.sessionId }) return@editUnlocked state
                state.copy(
                    ratings = (state.ratings + rating).takeLast(RATING_CAP),
                    changeLog = (state.changeLog + RadioChangeLogEntry(
                        id = state.nextId,
                        what = "rating",
                        detail = "¿Te gustó la radio? (${rating.seedLabel}): ${if (rating.liked) "Me gustó" else "No me gustó"}",
                        at = rating.at,
                    )).takeLast(CHANGELOG_CAP),
                    nextId = state.nextId + 1,
                )
            }
        }
    }

    override suspend fun ratings(): List<RadioRating> = read().ratings.reversed()

    override suspend fun hasRating(sessionId: Long): Boolean = read().ratings.any { it.sessionId == sessionId }

    override suspend fun changeLog(limit: Int): List<RadioChangeLogEntry> = read().changeLog.takeLast(limit).reversed()

    override suspend fun clear(scope: RadioDeleteScope, seedLabel: String?) {
        mutex.withLock {
            editUnlocked { state ->
                var next = state
                when (scope) {
                    RadioDeleteScope.THIS_STATION -> if (seedLabel != null) {
                        next = next.copy(events = next.events.filterNot { it.sessionLabel == seedLabel })
                    }
                    RadioDeleteScope.SHARED_PROFILE -> next = next.copy(
                        shared = ScopeState(),
                        events = next.events.filterNot { it.scope == RadioProfileScope.SHARED.key },
                    )
                    RadioDeleteScope.GLOBAL_PROFILE -> next = next.copy(
                        global = ScopeState(),
                        events = next.events.filterNot { it.scope == RadioProfileScope.GLOBAL.key },
                    )
                    RadioDeleteScope.CONNECTED_SOURCES -> next = next.copy(sourceFlags = emptyMap(), global = ScopeState())
                    RadioDeleteScope.EVERYTHING -> next = ProfilesState()
                }
                val what = when (scope) {
                    RadioDeleteScope.THIS_STATION -> "delete-station"
                    RadioDeleteScope.SHARED_PROFILE -> "delete-shared"
                    RadioDeleteScope.GLOBAL_PROFILE -> "delete-global"
                    RadioDeleteScope.CONNECTED_SOURCES -> "delete-sources"
                    RadioDeleteScope.EVERYTHING -> "delete-all"
                }
                next.copy(
                    changeLog = (next.changeLog + RadioChangeLogEntry(
                        id = next.nextId,
                        what = what,
                        detail = "Se eliminó el aprendizaje del ámbito ${scope.name}" +
                            (if (seedLabel != null) " (radio: $seedLabel)" else ""),
                        at = System.currentTimeMillis(),
                    )).takeLast(CHANGELOG_CAP),
                    nextId = next.nextId + 1,
                )
            }
        }
    }

    override suspend fun exportJson(): String {
        val state = read()
        return json.encodeToString(
            RadioExportDocument.serializer(),
            RadioExportDocument(exportedAt = System.currentTimeMillis(), state = state),
        )
    }

    override suspend fun isSourceEnabled(sourceKey: String): Boolean = read().sourceFlags[sourceKey] ?: true

    override suspend fun setSourceEnabled(sourceKey: String, enabled: Boolean) {
        mutex.withLock {
            editUnlocked { it.copy(sourceFlags = it.sourceFlags + (sourceKey to enabled)) }
        }
    }

    override suspend fun sourceFlags(): Map<String, Boolean> = read().sourceFlags

    companion object {
        private const val EVENT_CAP = 4_000
        private const val FEEDBACK_CAP = 300
        private const val RATING_CAP = 60
        private const val CHANGELOG_CAP = 300

        private fun Map<String, Double>.plusAssignDelta(key: String, delta: Double): Map<String, Double> =
            plus(key to ((this[key] ?: 0.0) + delta))
    }
}

private fun ScopeState.replayFrom(event: RadioLearnEvent): ScopeState = ScopeState(
    artists = artists.plus(event.artistKey to ((artists[event.artistKey] ?: 0.0) + event.artistDelta)),
    songs = event.songKey?.let { songs.plus(it to ((songs[it] ?: 0.0) + event.songDelta)) } ?: songs,
)

/**
 * The same store, entirely in memory: what hand-built tests and a player without Hilt get, so the
 * engine's behavior is identical with or without a filesystem behind it.
 */
class MemoryRadioProfiles : RadioProfiles {
    private val mutex = Mutex()
    private var state = ProfilesState()

    override suspend fun learn(
        scope: RadioProfileScope,
        kind: String,
        artistKey: String,
        songKey: String?,
        artistDelta: Double,
        songDelta: Double,
        reason: String,
        confidence: Double,
        sessionLabel: String?,
        atMs: Long,
    ) = mutex.withLock {
        val event = RadioLearnEvent(state.nextId, scope.key, kind, artistKey, songKey, artistDelta, songDelta, reason, confidence, sessionLabel, atMs)
        when (scope) {
            RadioProfileScope.SHARED -> state = state.copy(
                shared = state.shared.copy(
                    artists = state.shared.artists + (artistKey to ((state.shared.artists[artistKey] ?: 0.0) + artistDelta)),
                    songs = if (songKey == null) state.shared.songs else
                        state.shared.songs + (songKey to ((state.shared.songs[songKey] ?: 0.0) + songDelta)),
                ),
            )
            RadioProfileScope.GLOBAL -> state = state.copy(
                global = state.global.copy(
                    artists = state.global.artists + (artistKey to ((state.global.artists[artistKey] ?: 0.0) + artistDelta)),
                    songs = if (songKey == null) state.global.songs else
                        state.global.songs + (songKey to ((state.global.songs[songKey] ?: 0.0) + songDelta)),
                ),
            )
            RadioProfileScope.OWN -> Unit // the own profile is the session's live one
        }
        state = state.copy(events = (state.events + event).takeLast(4_000), nextId = state.nextId + 1)
        Unit
    }

    override suspend fun scores(scope: RadioProfileScope): ProfileScores = mutex.withLock {
        when (scope) {
            RadioProfileScope.SHARED -> ProfileScores(state.shared.artists, state.shared.songs)
            RadioProfileScope.GLOBAL -> ProfileScores(state.global.artists, state.global.songs)
            RadioProfileScope.OWN -> ProfileScores.Empty
        }
    }

    override suspend fun events(limit: Int): List<RadioLearnEvent> = mutex.withLock { state.events.takeLast(limit).reversed() }

    override suspend fun rebuild(): Int = mutex.withLock {
        var shared = ScopeState()
        var global = ScopeState()
        for (event in state.events) {
            when (event.scope) {
                RadioProfileScope.SHARED.key -> shared = shared.replayFrom(event)
                RadioProfileScope.GLOBAL.key -> global = global.replayFrom(event)
            }
        }
        state = state.copy(shared = shared, global = global)
        state.events.size
    }

    override suspend fun addFeedback(entry: RadioFeedbackEntry): RadioFeedbackEntry = mutex.withLock {
        val withId = entry.copy(id = state.nextId)
        state = state.copy(
            feedback = (state.feedback + withId).takeLast(300),
            changeLog = (state.changeLog + RadioChangeLogEntry(state.nextId, "feedback", withId.artist + " — " + withId.title, withId.at)).takeLast(300),
            nextId = state.nextId + 1,
        )
        withId
    }

    override suspend fun feedback(limit: Int): List<RadioFeedbackEntry> = mutex.withLock { state.feedback.takeLast(limit).reversed() }

    override suspend fun revertFeedback(id: Long): Boolean = mutex.withLock {
        val entry = state.feedback.firstOrNull { it.id == id } ?: return false
        if (entry.reverted) return false
        state = state.copy(feedback = state.feedback.map { if (it.id == id) it.copy(reverted = true) else it })
        val artistKey = entry.artistKey.ifBlank { entry.artist.trim().lowercase() }
        val songKey = entry.songKey.ifBlank { entry.artist.trim().lowercase() + "|" + entry.title.trim().lowercase() }
        for (scopeKey in entry.scopes) {
            val scope = RadioProfileScope.entries.firstOrNull { it.key == scopeKey } ?: continue
            if (scope == RadioProfileScope.OWN) continue
            val before = if (scope == RadioProfileScope.SHARED) state.shared else state.global
            val after = before.copy(
                artists = before.artists + (artistKey to ((before.artists[artistKey] ?: 0.0) - entry.artistDelta)),
                songs = before.songs + (songKey to ((before.songs[songKey] ?: 0.0) - entry.songDelta)),
            )
            state = if (scope == RadioProfileScope.SHARED) state.copy(shared = after) else state.copy(global = after)
        }
        state = state.copy(
            changeLog = (state.changeLog + RadioChangeLogEntry(state.nextId, "revert", "#${entry.id}", System.currentTimeMillis())).takeLast(300),
            nextId = state.nextId + 1,
        )
        true
    }

    override suspend fun recordRating(rating: RadioRating) = mutex.withLock {
        if (state.ratings.none { it.sessionId == rating.sessionId }) {
            state = state.copy(
                ratings = (state.ratings + rating).takeLast(60),
                changeLog = (state.changeLog + RadioChangeLogEntry(state.nextId, "rating", "${rating.seedLabel}: ${if (rating.liked) "Me gustó" else "No me gustó"}", rating.at)).takeLast(300),
                nextId = state.nextId + 1,
            )
        }
        Unit
    }

    override suspend fun ratings(): List<RadioRating> = mutex.withLock { state.ratings.reversed() }

    override suspend fun hasRating(sessionId: Long): Boolean = mutex.withLock { state.ratings.any { it.sessionId == sessionId } }

    override suspend fun changeLog(limit: Int): List<RadioChangeLogEntry> = mutex.withLock { state.changeLog.takeLast(limit).reversed() }

    override suspend fun clear(scope: RadioDeleteScope, seedLabel: String?) = mutex.withLock {
        when (scope) {
            RadioDeleteScope.THIS_STATION -> if (seedLabel != null) state = state.copy(events = state.events.filterNot { it.sessionLabel == seedLabel })
            RadioDeleteScope.SHARED_PROFILE -> state = state.copy(
                shared = ScopeState(),
                events = state.events.filterNot { it.scope == RadioProfileScope.SHARED.key },
            )
            RadioDeleteScope.GLOBAL_PROFILE -> state = state.copy(
                global = ScopeState(),
                events = state.events.filterNot { it.scope == RadioProfileScope.GLOBAL.key },
            )
            RadioDeleteScope.CONNECTED_SOURCES -> state = state.copy(sourceFlags = emptyMap(), global = ScopeState())
            RadioDeleteScope.EVERYTHING -> state = ProfilesState()
        }
        Unit
    }

    override suspend fun exportJson(): String = mutex.withLock {
        Json.encodeToString(
            RadioExportDocument.serializer(),
            RadioExportDocument(exportedAt = 0L, state = state),
        )
    }

    override suspend fun isSourceEnabled(sourceKey: String): Boolean = mutex.withLock { state.sourceFlags[sourceKey] ?: true }

    override suspend fun setSourceEnabled(sourceKey: String, enabled: Boolean) = mutex.withLock {
        state = state.copy(sourceFlags = state.sourceFlags + (sourceKey to enabled))
        Unit
    }

    override suspend fun sourceFlags(): Map<String, Boolean> = mutex.withLock { state.sourceFlags }
}
