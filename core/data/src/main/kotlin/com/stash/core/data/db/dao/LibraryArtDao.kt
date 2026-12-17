package com.stash.core.data.db.dao

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Query
import com.stash.core.data.db.entity.TrackEntity

/**
 * The library's covers by words, for Your record (feature:record `LibraryArtIndex`): the songs that have a cover of their own
 * (a file here, or a remote address), as the few columns a cover is found by. Read once per record opened. Nothing here writes.
 */
@Dao
interface LibraryArtDao {

    /** A track's words and its cover: a file here ([path], absolute), else a remote address ([url]). */
    data class TrackArt(
        val title: String,
        val artist: String,
        @ColumnInfo(name = "album_artist") val albumArtist: String,
        val album: String,
        @ColumnInfo(name = "album_art_path") val path: String?,
        @ColumnInfo(name = "album_art_url") val url: String?,
    )

    /** A scanned song's words and its embedded cover's file name (in `filesDir/scanned_art/`). */
    data class ScannedArt(
        val title: String,
        val artist: String,
        val album: String,
        @ColumnInfo(name = "album_art_path") val name: String,
    )

    /** Every track with a cover, oldest row first. */
    @Query(
        """
        SELECT title, artist, album_artist, album, album_art_path, album_art_url FROM tracks
        WHERE (album_art_path IS NOT NULL AND album_art_path != '') OR (album_art_url IS NOT NULL AND album_art_url != '')
        ORDER BY id
        """,
    )
    suspend fun trackArt(): List<TrackArt>

    /** Every scanned song with an embedded cover ("" is none, NULL not looked at yet), oldest row first. */
    @Query(
        """
        SELECT title, artist, album, album_art_path FROM scanned_songs
        WHERE album_art_path IS NOT NULL AND album_art_path != ''
        ORDER BY id
        """,
    )
    suspend fun scannedArt(): List<ScannedArt>

    /**
     * The downloaded-art backfill's candidate walk, keyed by cursor instead
     * of offset (audit F2, 2026-12-10): each page asks for ids AFTER the
     * highest one already processed, so the result set shrinking under the
     * walk — rows stamped with a real address leave it — can never shift an
     * unvisited candidate into a span the walk has already skipped, the way
     * an OFFSET walk can under a concurrent stamp. The walk drains the whole
     * library through this query, one
     * [com.stash.data.download.backfill.DownloadedArtBackfillWorker.BATCH_SIZE]
     * page at a time; the same selection [com.stash.core.data.db.dao.TrackDao.getTracksNeedingDownloadedArt]
     * makes, addressed by id.
     */
    @Query(
        """
        SELECT * FROM tracks
        WHERE is_downloaded = 1
          AND file_path IS NOT NULL
          AND id > :afterId
          AND (album_art_path IS NULL
               OR (:includeEmbedded AND album_art_path LIKE 'embedded:%')
               OR (:includeChecked AND album_art_path = ''))
        ORDER BY id ASC
        LIMIT :limit
        """
    )
    suspend fun getTracksNeedingDownloadedArtAfter(
        afterId: Long,
        limit: Int,
        includeEmbedded: Boolean,
        includeChecked: Boolean = false,
    ): List<TrackEntity>

    /**
     * How many rows carry [path] as their cover address right now — the
     * per-file re-check Cleanup does immediately before each delete (audit
     * C2/F4): the bulk reference check is a snapshot, and a save that stamps
     * its durable copy after it must not lose the file to a delete.
     */
    @Query("SELECT COUNT(*) FROM tracks WHERE album_art_path = :path")
    suspend fun countTracksWithAlbumArtPath(path: String): Int
}
