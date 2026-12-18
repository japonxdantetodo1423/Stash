package com.stash.core.data.radio.intelligence

import com.stash.core.common.primaryArtist
import com.stash.core.data.db.dao.RadioIntelligenceDao
import com.stash.core.data.db.dao.RecsHistoryDao
import com.stash.core.data.db.entity.RadioInteractionEntity
import com.stash.core.data.db.entity.RadioQueuedReasonEntity
import com.stash.core.data.db.entity.RadioSessionEntity
import com.stash.core.data.recs.ArtistKey
import com.stash.core.data.recs.Freshness
import com.stash.core.data.recs.SongKey
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * What one queued song was scored and explained as, by the engine that queued it.
 *
 * [order] is where the engine wants it among its batch (0 first); the player may still place
 * protected songs (the seed, a Play next) ahead of it.
 */
data class ScoredSong(
    val trackId: Long,
    val order: Int,
    val reason: SongReason,
)

/** The engine's answer to the player's queue snapshot: the future's new order, and the refill. */
data class DynamicQueuePlan(
    val movable: List<RadioQueueManager.MovableSong>,
    val newOrder: List<RadioQueueManager.MovableSong>,
    val refill: Int,
    val isNoOp: Boolean,
)

/**
 * The Smart Radio's memory: the session rows (what each station learnt, why each song was queued)
 * and the listener's own history read the one way the whole app records it.
 *
 * The detailed interactions are written on a single background thread (one channel, one writer —
 * the pattern [com.stash.core.data.listening.ListeningRecorder] uses) so a burst of player events
 * can never write the same song's lesson twice or interleave two sessions' rows. Reads are direct.
 */
@Singleton
class RadioHistoryRepository @Inject constructor(
    private val dao: RadioIntelligenceDao,
    private val recsHistory: RecsHistoryDao,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (write in writes) {
                try {
                    write()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The lesson is lost, never the radio: a failed write must not kill the writer.
                    android.util.Log.w(TAG, "a radio lesson could not be saved", e)
                }
            }
        }
    }

    // ── Sessions ────────────────────────────────────────────────────

    /** Opens a session row; its id is what every interaction and reason hangs from. */
    suspend fun openSession(
        seedLabel: String,
        engineKey: String,
        config: SmartRadioConfig,
        nowMs: Long,
    ): Long = dao.insertSession(
        RadioSessionEntity(
            seedLabel = seedLabel,
            engine = engineKey,
            learningMode = config.learningMode.key,
            queueSizeMode = config.queueSize.key,
            discoveryLevel = config.discovery.key,
            startedAt = nowMs,
        ),
    )

    /** Closes the session (once; an already-closed one is left as it was). Queued on the writer. */
    fun endSession(sessionId: Long, nowMs: Long) {
        writes.trySend { dao.endSession(sessionId, nowMs) }
    }

    suspend fun session(sessionId: Long): RadioSessionEntity? = dao.sessionById(sessionId)

    // ── Interactions ────────────────────────────────────────────────

    /** Learns one interaction, on the writer thread: the row is the session's detailed history. */
    fun learn(sessionId: Long, interaction: RadioInteraction, nowMs: Long) {
        val kind = when (interaction) {
            is RadioInteraction.Played -> "Played"
            is RadioInteraction.Skipped -> "Skipped"
            is RadioInteraction.Liked -> "Liked"
            is RadioInteraction.Unliked -> "Unliked"
            is RadioInteraction.Repeated -> "Repeated"
            is RadioInteraction.ReturnedTo -> "ReturnedTo"
        }
        val position = (interaction as? RadioInteraction.Skipped)?.positionRatio
        writes.trySend {
            dao.insertInteraction(
                RadioInteractionEntity(
                    sessionId = sessionId,
                    trackId = interaction.trackId,
                    kind = kind,
                    positionRatio = position,
                    artistKey = interaction.artistKey,
                    songKey = interaction.songKey,
                    at = nowMs,
                ),
            )
        }
    }

    /** Everything one session learnt, oldest first: the profile is rebuilt from this after a process death. */
    suspend fun interactions(sessionId: Long): List<RadioInteractionEntity> = dao.interactionsOf(sessionId)

    /** The detailed events are cache; the summaries (the profiles built from them) are what stay. */
    fun prune(beforeMs: Long) {
        writes.trySend { dao.pruneInteractionsBefore(beforeMs) }
    }

    // ── Queued-song reasons ─────────────────────────────────────────

    /** Records (or replaces) why a song was queued. */
    fun remember(sessionId: Long, trackId: Long, copy: Int, reason: SongReason, nowMs: Long) {
        writes.trySend {
            dao.upsertReason(
                RadioQueuedReasonEntity(sessionId = sessionId, trackId = trackId, copy = copy, reason = reason.encode(), at = nowMs),
            )
        }
    }

    suspend fun reasons(sessionId: Long): Map<Long, String> =
        dao.reasonsOf(sessionId).associate { it.trackId to it.reason }

    // ── The global profile's raw reads ─────────────────────────────

    /**
     * The affinity key of an artist: the same fold everywhere (the station's candidates, the
     * listener's history, the sessions), so "Slowdive" in a queue row and "slowdive" in the
     * listening history are one artist.
     */
    fun artistAffinityKey(artist: String): String = ArtistKey.of(artist.primaryArtist())

    /** The song's key, as [SongKey] writes it everywhere else in the app. */
    fun songAffinityKey(artist: String, title: String): String = SongKey.of(artist, title)

    suspend fun globalArtistPlays(sinceMs: Long) = dao.globalArtistPlaysSince(sinceMs)

    suspend fun globalSongPlays(sinceMs: Long) = dao.globalSongPlaysSince(sinceMs)

    suspend fun globalLikedSongs() = dao.globalLikedSongs()

    suspend fun globalEarlySkippedArtists(sinceMs: Long, earlyMs: Long) = dao.globalEarlySkipArtistsSince(sinceMs, earlyMs)

    suspend fun tasteArtistKeys() = dao.tasteArtistKeys().map { it.artistKey }.toSet()

    /**
     * Song keys heard OR skipped in the last [days] days, as [Freshness] counts them (the same
     * no-repeat set stations v2 uses): a queued song the listener just heard plays a little
     * cooler, and a station does not hand them the same song again.
     */
    suspend fun recentlyHeardSongKeys(days: Int = Freshness.NO_REPEAT_DAYS): Set<String> =
        recsHistory.heardSince(System.currentTimeMillis() - days * DAY_MS)
            .map { SongKey.of(it.artist, it.title) }
            .toSet()

    companion object {
        private const val TAG = "SmartRadio"
        private const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
