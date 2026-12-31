package com.stash.feature.settings

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.SmartRadioPreference
import com.stash.core.data.radio.intelligence.RadioDeleteScope
import com.stash.core.data.radio.intelligence.RadioLearningSource
import com.stash.core.data.radio.intelligence.RadioLearningSourceId
import com.stash.core.data.radio.intelligence.RadioProfileScope
import com.stash.core.data.radio.intelligence.RadioProfiles
import com.stash.core.data.radio.intelligence.RadioSourceManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** An affinity the summary lists: a song (with its artist) or an artist, with the score it reached. */
data class SmartRadioAffinity(val title: String, val subtitle: String, val score: Double)

/** One entry of the change log the privacy screen reads. */
data class SmartRadioChange(val what: String, val detail: String, val at: String)

/** The raw learning summary: what the radio learned and stored, as counts the UI labels itself. */
data class SmartRadioSummary(
    val events: Int = 0,
    val artists: Int = 0,
    val songs: Int = 0,
    val feedback: Int = 0,
    val ratings: Int = 0,
    val sharedArtists: Int = 0,
    val sharedSongs: Int = 0,
    val globalArtists: Int = 0,
    val globalSongs: Int = 0,
    val topArtists: List<SmartRadioAffinity> = emptyList(),
    val favoriteSongs: List<SmartRadioAffinity> = emptyList(),
    val changes: List<SmartRadioChange> = emptyList(),
) {
    val isEmpty: Boolean get() = events == 0 && feedback == 0 && ratings == 0
}

/**
 * The Smart Radio section's own state (2026-12-31): the three switches on [SmartRadioPreference],
 * the learning summary, the sources with their switches, and the privacy actions — each bound to
 * the real store ([RadioProfiles]) the engine writes to, so what this screen shows is exactly what
 * the stations learned.
 */
@HiltViewModel
class SmartRadioSettingsViewModel @Inject constructor(
    private val preference: SmartRadioPreference,
    private val profiles: RadioProfiles,
    private val sourceManager: RadioSourceManager,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    /** The three switches. The defaults are true: a fresh install sees the feature on. */
    val enabled: StateFlow<Boolean> = preference.enabled
        .catch { emit(true) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val personalization: StateFlow<Boolean> = preference.personalization
        .catch { emit(true) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val collection: StateFlow<Boolean> = preference.collection
        .catch { emit(true) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    private val _summary = MutableStateFlow<SmartRadioSummary?>(null)
    val summary: StateFlow<SmartRadioSummary?> = _summary.asStateFlow()

    private val _sourceRows = MutableStateFlow<List<RadioLearningSource>>(emptyList())
    val sourceRows: StateFlow<List<RadioLearningSource>> = _sourceRows.asStateFlow()

    init {
        refresh()
    }

    fun setEnabled(on: Boolean) = viewModelScope.launch { preference.setEnabled(on) }
    fun setPersonalization(on: Boolean) = viewModelScope.launch { preference.setPersonalization(on) }
    fun setCollection(on: Boolean) = viewModelScope.launch { preference.setCollection(on) }

    /** Re-reads the summary and the sources: called on open and after every privacy action. */
    fun refresh() {
        viewModelScope.launch {
            _summary.value = readSummary()
            _sourceRows.value = runCatching { sourceManager.sources() }.getOrDefault(emptyList())
        }
    }

    fun setSourceEnabled(id: RadioLearningSourceId, on: Boolean) {
        viewModelScope.launch {
            sourceManager.setEnabled(id, on)
            refresh()
        }
    }

    fun rebuildProfiles() {
        viewModelScope.launch {
            runCatching { profiles.rebuild() }
            refresh()
        }
    }

    fun clearSharedProfile() = clear(RadioDeleteScope.SHARED_PROFILE)
    fun clearGlobalProfile() = clear(RadioDeleteScope.GLOBAL_PROFILE)
    fun resetSources() = clear(RadioDeleteScope.CONNECTED_SOURCES)
    fun clearEverything() = clear(RadioDeleteScope.EVERYTHING)

    private fun clear(scope: RadioDeleteScope) {
        viewModelScope.launch {
            runCatching { profiles.clear(scope) }
            refresh()
        }
    }

    /** Writes the export document to the URI the create-document picker returned. */
    fun exportTo(uri: Uri) {
        viewModelScope.launch {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(profiles.exportJson().toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    private suspend fun readSummary(): SmartRadioSummary = try {
        val events = profiles.events(EVENT_WINDOW)
        val feedback = profiles.feedback(FEEDBACK_WINDOW)
        val ratings = profiles.ratings()
        val shared = profiles.scores(RadioProfileScope.SHARED)
        val global = profiles.scores(RadioProfileScope.GLOBAL)
        val changeLog = profiles.changeLog(CHANGES_WINDOW)

        val artistScores = (shared.artists.asSequence() + global.artists.asSequence())
            .groupBy({ it.key }, { it.value })
            .mapValues { (_, values) -> values.sum() }
        val songScores = (shared.songs.asSequence() + global.songs.asSequence())
            .groupBy({ it.key }, { it.value })
            .mapValues { (_, values) -> values.sum() }

        SmartRadioSummary(
            events = events.size,
            artists = artistScores.size,
            songs = songScores.size,
            feedback = feedback.size,
            ratings = ratings.size,
            sharedArtists = shared.artists.size,
            sharedSongs = shared.songs.size,
            globalArtists = global.artists.size,
            globalSongs = global.songs.size,
            topArtists = artistScores.entries
                .sortedByDescending { it.value }
                .take(TOP_LISTED)
                .map { (artist, score) -> SmartRadioAffinity(title = artist, subtitle = "", score = score) },
            favoriteSongs = songScores.entries
                .sortedByDescending { it.value }
                .take(TOP_LISTED)
                .map { (key, score) ->
                    SmartRadioAffinity(
                        title = key.substringAfter('|'),
                        subtitle = key.substringBefore('|'),
                        score = score,
                    )
                },
            changes = changeLog.map { entry ->
                SmartRadioChange(
                    what = entry.what,
                    detail = entry.detail,
                    at = TIME_FORMAT.format(Instant.ofEpochMilli(entry.at).atZone(ZoneId.systemDefault())),
                )
            },
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        SmartRadioSummary()
    }

    companion object {
        /** The store caps events at 4 000 and feedback at 300; the windows read them whole. */
        private const val EVENT_WINDOW = 4_000
        private const val FEEDBACK_WINDOW = 300
        private const val CHANGES_WINDOW = 6
        private const val TOP_LISTED = 8

        private val TIME_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("d MMM yyyy HH:mm")
    }
}
