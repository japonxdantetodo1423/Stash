package com.stash.core.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.stash.core.data.db.entity.ArtistImageEntity
import kotlinx.coroutines.flow.Flow

/**
 * Storage for the cached artist photos backing the Library Artists tab.
 *
 * The write path is entirely worker-owned ([ArtistImageBackfillWorker]); the
 * Library only ever reads. Reads are targeted per-artist ([observeByName],
 * COLLATE NOCASE) so the detail screen subscribes to one row instead of the
 * whole table, and writes are batched into a single transaction so a backfill
 * pass re-emits the observable flow once instead of once per artist.
 */
@Dao
interface ArtistImageDao {

    /** All cached artist photos — keyed by primary artist name. */
    @Query("SELECT * FROM artist_images")
    fun observeAll(): Flow<List<ArtistImageEntity>>

    /**
     * The photo row for one primary-artist name, or null when that name has
     * never been attempted. COLLATE NOCASE — a case variant of the stored key
     * ("aarne" vs "Aarne") still resolves, matching the worker's case-
     * insensitive collapse.
     */
    @Query("SELECT * FROM artist_images WHERE artist_name = :name COLLATE NOCASE")
    fun observeByName(name: String): Flow<ArtistImageEntity?>

    /** Every artist name that has already been attempted (photo or sentinel). */
    @Query("SELECT artist_name FROM artist_images")
    suspend fun observedNames(): List<String>

    /**
     * Every distinct track artist credit the Library Artists tab can show —
     * the same scope as `TrackDao.getAllArtists(includeNotDownloaded, libraryOnly)`, whose
     * credits the tab turns into cards by primary act. Kept identical on
     * purpose: every name here costs one InnerTube search, so the set must be
     * exactly the cards the tab renders, no more. Change the two together.
     *
     * [includeNotDownloaded] is the Download switch: false (Download) =
     * downloaded tracks only, true (Stream only) = every track, as the tab
     * shows in that mode. [libraryOnly] is the tab's "In your library" filter ([IN_LIBRARY],
     * false in Download), so a narrowed tab doesn't spend searches on artists it hides. The worker
     * passes the current settings.
     */
    @Query(
        """
        SELECT DISTINCT artist FROM tracks t
        WHERE artist != '' AND (is_downloaded = 1 OR source = 'CLOUD' OR :includeNotDownloaded)
          AND (:libraryOnly = 0 OR (""" + IN_LIBRARY + """))
        """,
    )
    suspend fun distinctArtistNames(includeNotDownloaded: Boolean, libraryOnly: Boolean): List<String>

    /**
     * Insert or replace photo rows in ONE transaction ([ArtistImageEntity.artistName]
     * is the key). Batching the whole pass into a single write keeps
     * [observeAll]/[observeByName] from re-emitting the flow per upsert.
     */
    @Transaction
    suspend fun upsertAll(entities: List<ArtistImageEntity>) {
        upsertRows(entities)
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRows(entities: List<ArtistImageEntity>)

    /**
     * Photo rows whose URL is resolved but whose durable file is not there yet
     * — the photo-file backfill's work list. A row stamped with the ""
     * checked-and-none sentinel is NOT pending (that URL answered "no" for
     * good), and neither is a row that already has its file.
     */
    @Query(
        "SELECT * FROM artist_images WHERE image_url IS NOT NULL AND image_path IS NULL LIMIT :limit",
    )
    suspend fun rowsNeedingPhotoFile(limit: Int): List<ArtistImageEntity>

    /** Records one downloaded photo file. COLLATE NOCASE, like every lookup on this table. */
    @Query("UPDATE artist_images SET image_path = :path WHERE artist_name = :name COLLATE NOCASE")
    suspend fun setImagePath(name: String, path: String)

    /**
     * Stamps a whole file pass in ONE transaction, so [observeAll]/
     * [observeByName] re-emit once per pass instead of once per download —
     * the same batching [upsertAll] gives the resolution pass.
     */
    @Transaction
    suspend fun setImagePaths(paths: List<Pair<String, String>>) {
        paths.forEach { (name, path) -> setImagePath(name, path) }
    }
}