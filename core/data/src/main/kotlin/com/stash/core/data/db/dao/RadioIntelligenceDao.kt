package com.stash.core.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.stash.core.data.db.entity.RadioInteractionEntity
import com.stash.core.data.db.entity.RadioQueuedReasonEntity
import com.stash.core.data.db.entity.RadioSessionEntity

/** One artist the listener has a history with, from the app's own listening events. */
data class RadioArtistPlays(
    val artistKey: String,
    val plays: Int,
    val lastAt: Long,
)

/** One song the same way, for the song-level affinities. */
data class RadioSongPlays(
    val songKey: String,
    val artistKey: String,
    val plays: Int,
    val lastAt: Long,
)

/**
 * The Smart Radio's own tables (sessions, the interactions each one learnt from, and the reason each
 * queued song was queued) plus the read side of what the whole app already records: plays come from
 * `listening_events`, skips from `track_skip_events`, likes from `tracks.stash_liked_at` — the same
 * rows Last.fm scrobbling, Stash Mixes and History read, so the global profile is the listener's
 * real history and not a second, drifting copy of it.
 *
 * The status counts feed the source manager's six UI states, and the whole-scope deletions are what
 * the privacy screen's scopes run against (they delete the Smart Radio's OWN rows only — never the
 * listening history, the likes or the downloads).
 */
@Dao
interface RadioIntelligenceDao {

    // ── Sessions ────────────────────────────────────────────────────

    @Insert
    suspend fun insertSession(session: RadioSessionEntity): Long

    @Query("UPDATE radio_sessions SET ended_at = :endedAt WHERE id = :sessionId AND ended_at IS NULL")
    suspend fun endSession(sessionId: Long, endedAt: Long): Int

    @Query("SELECT * FROM radio_sessions WHERE id = :sessionId")
    suspend fun sessionById(sessionId: Long): RadioSessionEntity?

    @Query("SELECT * FROM radio_sessions WHERE ended_at IS NULL ORDER BY id DESC LIMIT 1")
    suspend fun openSession(): RadioSessionEntity?

    @Query("SELECT * FROM radio_sessions ORDER BY id DESC")
    suspend fun allSessions(): List<RadioSessionEntity>

    @Query("DELETE FROM radio_sessions WHERE id = :sessionId")
    suspend fun deleteSession(sessionId: Long)

    // ── Interactions (per session, prunable) ────────────────────────

    @Insert
    suspend fun insertInteraction(interaction: RadioInteractionEntity): Long

    /** Everything one session learnt, oldest first: the session profile is rebuilt from this. */
    @Query("SELECT * FROM radio_interactions WHERE session_id = :sessionId ORDER BY at, id")
    suspend fun interactionsOf(sessionId: Long): List<RadioInteractionEntity>

    /** The detailed events are cache: summaries are what survives (the design's long-term policy). */
    @Query("DELETE FROM radio_interactions WHERE at < :beforeMs")
    suspend fun pruneInteractionsBefore(beforeMs: Long): Int

    @Query("DELETE FROM radio_interactions WHERE session_id = :sessionId")
    suspend fun deleteInteractionsOf(sessionId: Long)

    // ── Queued-song reasons ─────────────────────────────────────────

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertReason(reason: RadioQueuedReasonEntity): Long

    /** The queue's rows in one read, for "why is this next" under each Up next row. */
    @Query("SELECT * FROM radio_queued_reasons WHERE session_id = :sessionId ORDER BY at")
    suspend fun reasonsOf(sessionId: Long): List<RadioQueuedReasonEntity>

    @Query("DELETE FROM radio_queued_reasons WHERE session_id = :sessionId")
    suspend fun deleteReasonsOf(sessionId: Long)

    /** A session's own rows go when it does, in one transaction (the foreign keys are logical, not enforced). */
    @Transaction
    suspend fun deleteSessionCascade(sessionId: Long) {
        deleteReasonsOf(sessionId)
        deleteInteractionsOf(sessionId)
        deleteSession(sessionId)
    }

    /** Every session a station with this seed label opened (the privacy screen's "this radio" scope). */
    @Query("SELECT id FROM radio_sessions WHERE seed_label = :seedLabel")
    suspend fun sessionIdsOfLabel(seedLabel: String): List<Long>

    @Transaction
    suspend fun deleteSessionsOfLabel(seedLabel: String) {
        for (id in sessionIdsOfLabel(seedLabel)) deleteSessionCascade(id)
    }

    /** The EVERYTHING scope: every row the Smart Radio owns, in one transaction. History is untouched. */
    @Query("DELETE FROM radio_queued_reasons")
    suspend fun clearAllReasons()

    @Query("DELETE FROM radio_interactions")
    suspend fun clearAllInteractions()

    @Query("DELETE FROM radio_sessions")
    suspend fun clearAllSessions()

    @Transaction
    suspend fun clearAllRadioLearning() {
        clearAllReasons()
        clearAllInteractions()
        clearAllSessions()
    }

    // ── The global profile, read from the app's own history ─────────

    /** Plays per artist since [sinceMs] (canonical artist keys, straight off the rows the recorder writes). */
    @Query(
        """
        SELECT t.canonical_artist AS artistKey, COUNT(*) AS plays, MAX(e.started_at) AS lastAt
        FROM listening_events e JOIN tracks t ON t.id = e.track_id
        WHERE e.started_at >= :sinceMs AND e.origin_device IS NULL
        GROUP BY t.canonical_artist
        ORDER BY plays DESC
        """,
    )
    suspend fun globalArtistPlaysSince(sinceMs: Long): List<RadioArtistPlays>

    /** Plays per song since [sinceMs], the song-level half. [SongKey] order: artist first. */
    @Query(
        """
        SELECT t.canonical_artist || '|' || t.canonical_title AS songKey,
               t.canonical_artist AS artistKey,
               COUNT(*) AS plays, MAX(e.started_at) AS lastAt
        FROM listening_events e JOIN tracks t ON t.id = e.track_id
        WHERE e.started_at >= :sinceMs AND e.origin_device IS NULL
        GROUP BY t.canonical_title, t.canonical_artist
        ORDER BY plays DESC
        """,
    )
    suspend fun globalSongPlaysSince(sinceMs: Long): List<RadioSongPlays>

    /** The liked songs (heart in Stash; `stash_liked_at` set), newest first. [SongKey] order: artist first. */
    @Query(
        """
        SELECT t.canonical_artist || '|' || t.canonical_title AS songKey,
               t.canonical_artist AS artistKey,
               0 AS plays, t.stash_liked_at AS lastAt
        FROM tracks t
        WHERE t.stash_liked_at IS NOT NULL
        ORDER BY t.stash_liked_at DESC
        """,
    )
    suspend fun globalLikedSongs(): List<RadioSongPlays>

    /** Early skips per artist since [sinceMs]: artists the listener keeps rejecting play cooler. */
    @Query(
        """
        SELECT t.canonical_artist AS artistKey, COUNT(*) AS plays, MAX(s.skipped_at) AS lastAt
        FROM track_skip_events s JOIN tracks t ON t.id = s.track_id
        WHERE s.skipped_at >= :sinceMs AND s.position_ms <= :earlyMs
        GROUP BY t.canonical_artist
        """,
    )
    suspend fun globalEarlySkipArtistsSince(sinceMs: Long, earlyMs: Long): List<RadioArtistPlays>

    /** The record taste's own song weights, when a taste has been worked out (one source the global profile leans on). */
    @Query(
        """
        SELECT artist_key AS artistKey, 0 AS plays, 0 AS lastAt
        FROM record_taste_songs WHERE avoid = 0 AND weight > 0
        GROUP BY artist_key
        """,
    )
    suspend fun tasteArtistKeys(): List<RadioArtistPlays>

    // ── Source status counts (the source manager's six UI states) ────

    @Query("SELECT COUNT(*) FROM tracks")
    suspend fun libraryTrackCount(): Int

    @Query("SELECT COUNT(*) FROM tracks WHERE is_downloaded = 1")
    suspend fun downloadedTrackCount(): Int

    @Query("SELECT COUNT(*) FROM tracks WHERE stash_liked_at IS NOT NULL")
    suspend fun likedTrackCount(): Int

    @Query("SELECT COUNT(*) FROM listening_events WHERE origin_device IS NULL")
    suspend fun localListenCount(): Int

    @Query("SELECT COUNT(*) FROM tracks WHERE source = 'SPOTIFY'")
    suspend fun spotifyRowTrackCount(): Int

    @Query("SELECT COUNT(*) FROM listening_events WHERE yt_scrobbled = 1")
    suspend fun ytScrobbledCount(): Int

    @Query("SELECT COUNT(*) FROM tracks WHERE soundcloud_id IS NOT NULL")
    suspend fun soundcloudTrackCount(): Int

    @Query("SELECT COUNT(*) FROM listening_events WHERE scrobbled = 1")
    suspend fun lastfmScrobbledCount(): Int

    @Query("SELECT COUNT(*) FROM listen_submissions WHERE target = 'listenbrainz'")
    suspend fun listenBrainzCount(): Int
}
