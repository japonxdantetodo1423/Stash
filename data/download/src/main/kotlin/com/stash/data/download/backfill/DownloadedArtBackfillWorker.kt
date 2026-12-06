package com.stash.data.download.backfill

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.stash.core.data.db.dao.LibraryArtDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.mapper.toDomain
import com.stash.core.model.AlbumCoverStorageMode
import com.stash.core.model.EmbeddedArtSource
import com.stash.data.download.files.AlbumArtCache
import com.stash.data.download.files.DownloadedCoverPolicy
import com.stash.data.download.files.DownloadedCoverStore
import com.stash.data.download.files.EmbeddedPictureReader
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * One-shot backfill that gives already-downloaded tracks the offline cover
 * the download pipeline started recording (see [DownloadedCoverStore], #928).
 * Rows downloaded before then only carry the remote `album_art_url` — which
 * is dead offline — so their library rows go blank until this pass runs.
 *
 * ## Loop shape
 * `getTracksNeedingDownloadedArt(limit=50, offset=0)` is called repeatedly,
 * offset always 0: every processed row leaves the `WHERE … album_art_path IS
 * NULL` result set the moment [TrackDao.setAlbumArtPath] fires with either a
 * cover address or the `""` checked-and-none sentinel (the same convention
 * `scanned_songs.album_art_path` uses). A batch that comes back empty ends
 * the loop; a cancel mid-pass leaves processed rows stamped and the next run
 * picks up the rest.
 *
 * ## Per row, two rungs
 *  1. The picture embedded in the audio file itself
 *     ([EmbeddedPictureReader]) — pure offline work, works for plain paths
 *     and SAF `content://` rows alike, and covers tracks with no usable art
 *     URL at all.
 *  2. The remote cover via [AlbumArtCache] (in-flight dedup, sizing and
 *     URL-canonicalisation all apply). Runs only when the embedded read
 *     came up empty and a URL exists; offline it resolves to null.
 *
 * ## Storage modes (#928)
 * The rungs follow the user's Album cover storage choice
 * ([DownloadedCoverPolicy]): a file that carries its own picture is
 * addressed `embedded:` — no copy written — in the read-from-audio-files and
 * combined modes, and given a durable copy in the permanent mode; a file
 * without one falls to the remote rung, whose cover is stored wherever the
 * mode stores a download's (the read-from-audio-files mode skips the remote
 * rung entirely: nothing it resolves would be written, and the row's URL
 * still draws online). A switch to the permanent mode re-runs this sweep
 * over the `embedded:` rows too ([includeEmbedded]), re-deriving them as
 * durable copies.
 *
 * The other two modes deliberately do NOT re-check the `embedded:` rows: the
 * combined mode derives an `embedded:` address for a file that carries its
 * own picture, which is exactly the condition that query selects on — the
 * row would be handed back for ever and the sweep would never end. Those
 * rows are already in the shape their mode wants.
 *
 * ## Termination
 * Every row this worker looks at gets stamped — a cover address or `""` —
 * so the batch query normally makes progress and the loop ends on the first
 * empty batch. The one case that can't progress is a stamp whose DB write
 * keeps failing (a write-broken database): the row stays `IS NULL` and the
 * batch query would hand it back forever, so the loop never continues past
 * a failed write: the run ends with [Result.retry] and WorkManager's backoff
 * spaces the next attempt, by which time every row stamped before the
 * failure stays stamped and only the unstamped tail is read again. The `""`
 * rows are retried wholesale on the next app version: the scheduler's
 * once-per-version gate (a new [BackfillVersionTracker] key) re-enqueues
 * the worker on every release — resetting those sentinels back to `NULL`
 * first, so the batch query actually selects them again — so a track whose
 * file was temporarily unreadable (or whose fetch failed offline) misses at
 * most one release, never forever. That trade (stamp and terminate, retry
 * per version) mirrors how [MetadataBackfillWorker] treats its own failures.
 *
 * ## The progress Library Health shows
 * The sweep is silent housekeeping no one waits on — but Library Health's
 * "Missing album covers" row (#928) does tell its story: every step lands
 * in [DownloadedArtBackfillStateStore] — on disk, so the row survives the
 * process the same way the WorkManager job does — as
 * [DownloadedArtBackfillState.Running] while the loop works (a whole-run
 * percentage against the snapshot total taken before the first batch) and
 * [DownloadedArtBackfillState.Done] when it ends (the rows that left with a
 * cover and the ones still without one). A run that ends in [Result.retry]
 * resets the slate to Idle: the sweep is not running between attempts, and
 * the row says so rather than freezing on a number.
 */
@HiltWorker
class DownloadedArtBackfillWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val trackDao: TrackDao,
    private val libraryArtDao: LibraryArtDao,
    private val albumArtCache: AlbumArtCache,
    private val pictureReader: EmbeddedPictureReader,
    private val coverStore: DownloadedCoverStore,
    private val coverPolicy: DownloadedCoverPolicy,
    private val stateStore: DownloadedArtBackfillStateStore,
) : CoroutineWorker(appContext, params) {

    /** How one row's processing ended — the counters [DownloadedArtBackfillState.Done] reports. */
    private enum class RowOutcome {
        /** The row left the sweep with a cover address. */
        ADDRESSED,
        /** The row was stamped with the `""` checked-and-none sentinel: nothing under the mode in force. */
        CHECKED_NONE,
        /** The stamp write itself failed — the run ends in retry. */
        WRITE_FAILED,
    }

    override suspend fun doWork(): Result {
        val mode = coverPolicy.mode()
        // Only the permanent mode re-checks rows already carrying an
        // "embedded:" address: a switch to it asked for durable copies, and
        // the re-derived row leaves the result set with a copy (never an
        // "embedded:" address again).
        //
        // The other modes must NOT re-check them: the combined mode derives
        // an "embedded:" address for a file that carries its own picture —
        // the very condition the query selects on — so re-deriving it would
        // hand back the same row for ever and the sweep would never end.
        val includeEmbedded = mode == AlbumCoverStorageMode.PERMANENT
        // The whole-run denominator, a snapshot before the first batch (see
        // the class KDoc): rows that change while the sweep runs shift the
        // stamps, not this number. A read that fails starts the walk at a
        // 0-of-0 opening rather than failing the sweep for it.
        val total = runCatching { libraryArtDao.countTracksNeedingDownloadedArt(includeEmbedded) }
            .onFailure { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "counting the rows needing art failed: ${e.message}")
            }
            .getOrDefault(0)
        runCatching { stateStore.setRunning(0, total) }
            .onFailure { e -> Log.w(TAG, "recording the sweep's start failed: ${e.message}") }
        var processed = 0
        var addressed = 0
        var stillMissing = 0
        // Safety net: a row that stays in the result set after its stamp
        // (a write that silently did nothing, a query that keeps matching
        // it) is stamped once and then skipped, so the sweep always ends.
        val seen = HashSet<Long>()
        while (true) {
            // OFFSET is always 0: each row leaves the result set via the
            // album_art_path stamp (a cover address OR the "" sentinel). See
            // the class KDoc.
            val batch = trackDao.getTracksNeedingDownloadedArt(BATCH_SIZE, offset = 0, includeEmbedded = includeEmbedded)
                .filter { seen.add(it.id) }
            if (batch.isEmpty()) {
                runCatching { stateStore.setDone(addressed, stillMissing) }
                    .onFailure { e -> Log.w(TAG, "recording the sweep's result failed: ${e.message}") }
                return Result.success()
            }
            for (entity in batch) {
                // A failed stamp write leaves the row IS NULL, so the next
                // offset-0 query would select it again forever. Stop the run
                // and let WorkManager's backoff retry instead.
                when (processEntity(entity, mode)) {
                    RowOutcome.ADDRESSED -> addressed++
                    RowOutcome.CHECKED_NONE -> stillMissing++
                    RowOutcome.WRITE_FAILED -> {
                        runCatching { stateStore.setIdle() }
                            .onFailure { e -> Log.w(TAG, "recording the interrupted sweep failed: ${e.message}") }
                        return Result.retry()
                    }
                }
                processed++
                runCatching { stateStore.setRunning(processed, total) }
                    .onFailure { e -> Log.w(TAG, "recording the sweep's progress failed: ${e.message}") }
            }
        }
    }

    /** Returns how the row ended (see [RowOutcome]); `path` is the address stamped, null for the sentinel. */
    private suspend fun processEntity(entity: TrackEntity, mode: AlbumCoverStorageMode): RowOutcome {
        val address = addressFor(entity, mode) ?: return stampOutcome(entity.id, null)
        return stampOutcome(entity.id, address)
    }

    /**
     * The address the row should carry under [mode], or null when this pass
     * found nothing for it: rung 1, the picture embedded in the row's own
     * audio file; rung 2, the remote cover (the copy-writing modes only —
     * the read-from-audio-files mode writes nothing the URL rung could
     * resolve, and the row's URL still draws online).
     */
    private suspend fun addressFor(entity: TrackEntity, mode: AlbumCoverStorageMode): String? {
        val pathString = entity.filePath ?: return null

        // Rung 1: the cover embedded in the audio file — offline, and the
        // bytes the file's own tags carry.
        val embedded = runCatching { pictureReader.read(pathString) }
            .onFailure { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "embedded read failed for ${entity.id}: ${e.message}")
            }
            .getOrNull()
        if (embedded != null) {
            when (mode) {
                // The file carries its own picture: address it, no copy.
                AlbumCoverStorageMode.ORIGINAL, AlbumCoverStorageMode.COMBINED ->
                    return EmbeddedArtSource.uriFor(pathString)
                AlbumCoverStorageMode.PERMANENT ->
                    coverStore.save(embedded)?.let { path -> return path }
            }
        }

        // Rung 2: the remote cover, through the same fetch/dedup rules the
        // download pipeline uses. Offline this resolves to null. The
        // read-from-audio-files mode skips it entirely: nothing it resolves
        // would be written anywhere, and the row's URL still draws online.
        if (mode == AlbumCoverStorageMode.ORIGINAL) return null
        return entity.albumArtUrl?.takeIf { it.isNotBlank() }?.let { url ->
            runCatching { albumArtCache.resolveArt(entity.toDomain()) }
                .onFailure { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.w(TAG, "art resolve failed for ${entity.id}: ${e.message}")
                }
                .getOrNull()
        }?.let { art -> runCatching { albumArtCache.persistArtFile(art) }.getOrNull() }
    }

    /**
     * Writes [path] on the row — a cover's address (a durable copy's
     * absolute path, or an `embedded:` address into the row's own audio
     * file), or `""` when null: "checked, and none obtainable this pass"
     * (keeps the batch query moving; retried wholesale on the next app
     * version). Returns how the row ended; [RowOutcome.WRITE_FAILED] only
     * when the write itself failed (disk full, a locked database) — the
     * caller ends the run with [Result.retry] rather than loop over the
     * row it could not stamp. Cancellation is never swallowed.
     */
    private suspend fun stampOutcome(trackId: Long, path: String?): RowOutcome =
        try {
            trackDao.setAlbumArtPath(trackId, path ?: "")
            if (path != null) RowOutcome.ADDRESSED else RowOutcome.CHECKED_NONE
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "setAlbumArtPath failed for $trackId: ${e.message}")
            RowOutcome.WRITE_FAILED
        }

    companion object {
        private const val TAG = "DownloadedArtBackfill"

        /**
         * Rows per batch. Each row costs a [android.media.MediaMetadataRetriever]
         * pass (and, when it has no embedded art, a possible network fetch), so
         * the batch stays small to bound both memory and the gap between
         * progress stamps. Same size as the metadata backfill's batch.
         */
        const val BATCH_SIZE = 50

        const val UNIQUE_WORK_NAME = "downloaded_art_backfill"
    }
}
