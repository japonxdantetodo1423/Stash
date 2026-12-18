package com.stash.core.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One Smart Radio session (a station that learnt while it played). The session keeps the
 * configuration it started with — the per-radio choice of learning mode, queue size and discovery —
 * so what the listener heard can be explained later even after the Settings default changes.
 */
@Entity(tableName = "radio_sessions", indices = [Index(value = ["started_at"])])
data class RadioSessionEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    /** What the sheet/seed called the station ("Slowdive", "Fade Into You + 2 more"). */
    @ColumnInfo(name = "seed_label")
    val seedLabel: String,

    /** The engine that provided the station's candidates (`RadioEngineId.key`). */
    @ColumnInfo(name = "engine")
    val engine: String,

    /** The session's per-radio choices, as chosen when it started (`RadioLearningMode.key` etc.). */
    @ColumnInfo(name = "learning_mode")
    val learningMode: String,

    @ColumnInfo(name = "queue_size_mode")
    val queueSizeMode: String,

    @ColumnInfo(name = "discovery_level")
    val discoveryLevel: String,

    @ColumnInfo(name = "started_at")
    val startedAt: Long,

    /** Null while the station is still playing; the moment it ended (station off, queue replaced). */
    @ColumnInfo(name = "ended_at")
    val endedAt: Long? = null,
)

/**
 * One interaction the station learnt from, kept per session (detailed history — prunable; the
 * profile summaries are what survive long-term, per the design's "resúmenes over eventos").
 */
@Entity(
    tableName = "radio_interactions",
    indices = [
        Index(value = ["session_id"]),
        Index(value = ["at"]),
        Index(value = ["track_id"]),
    ],
)
data class RadioInteractionEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    @ColumnInfo(name = "session_id")
    val sessionId: Long,

    @ColumnInfo(name = "track_id")
    val trackId: Long,

    /** The interaction's kind (`Played`, `Skipped`, `Liked`, `Unliked`, `Repeated`, `ReturnedTo`). */
    @ColumnInfo(name = "kind")
    val kind: String,

    /** How far into the song a skip came (0..1); NULL for the other kinds. */
    @ColumnInfo(name = "position_ratio")
    val positionRatio: Float? = null,

    /** The artist as the profile keys it (ArtistKey), so deleted tracks still learn. */
    @ColumnInfo(name = "artist_key")
    val artistKey: String,

    /** The song as the profile keys it (SongKey). */
    @ColumnInfo(name = "song_key")
    val songKey: String,

    @ColumnInfo(name = "at")
    val at: Long,
)

/**
 * Why a song was queued, kept while it is in the queue so "Up next" can explain each row, and kept
 * after it played so the History can. One row per (session, queued song, copy); the song's row is
 * replaced when the engine re-queues or re-ranks it.
 */
@Entity(
    tableName = "radio_queued_reasons",
    indices = [Index(value = ["session_id", "track_id", "copy"], unique = true)],
)
data class RadioQueuedReasonEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    @ColumnInfo(name = "session_id")
    val sessionId: Long,

    @ColumnInfo(name = "track_id")
    val trackId: Long,

    /** The copy ordinal of the song in the queue (a song queued twice explains twice). */
    @ColumnInfo(name = "copy")
    val copy: Int,

    /** [com.stash.core.data.radio.intelligence.SongReason.encode]. */
    @ColumnInfo(name = "reason")
    val reason: String,

    /** When the reason was written (the queueing or the last re-rank). */
    @ColumnInfo(name = "at")
    val at: Long,
)
