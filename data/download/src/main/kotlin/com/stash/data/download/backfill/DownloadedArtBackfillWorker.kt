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
 * `LibraryArtDao.getTracksNeedingDownloadedArtAfter(afterId=…, limit=50)` is
 * called repeatedly, each page asking for ids AFTER the highest one
 * processed so far. A row usually leaves the `WHERE … album_art_path IS
 * NULL` result set the moment [TrackDao.setAlbumArtPath] fires with a cover
 * address — but a re-checked row can KEEP matching after its stamp: the `""`
 * sentinel re-stamped `""` again, or a kept `embedded:` address (a failed
 * re-derivation, see below). The cursor walks past such a row all the same,
 * so every candidate is delivered exactly once — the fixes for the walks
 * that preceded this one (audit A1: only the first page was ever
 * re-checked; audit F2, 2026-12-10: an OFFSET walk could skip candidates
 * the shrinking result set shifted behind the offset). An empty page ends
 * the loop, and a cancel mid-pass leaves processed rows stamped and the
 * next run picks up the rest.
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
 * ## A mode switch
 * The rows stamped with the "" sentinel mean "no cover found under the mode
 * that was in force", not "no cover, ever". A mode switch asks for them to
 * be checked again ([includeChecked]): the remote cover or a copy may well
 * exist under the new rule. The mode the last pass ran under is recorded
 * (AlbumCoverStoragePreference), so the re-check happens once per switch
 * and not on every pass.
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
 * the worker on every release, so a track whose file was temporarily
 * unreadable (or whose fetch failed offline) misses at most one release,
 * never forever. That trade (stamp and terminate, retry per version)
 * mirrors how [MetadataBackfillWorker] treats its own failures.
 *
 * No banner or progress surface: the pass is silent housekeeping the user
 * sees as covers simply reappearing, not as work to wait on.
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
    private val preference: com.stash.core.data.prefs.AlbumCoverStoragePreference,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val mode = coverPolicy.mode()
        // Only the permanent mode re-checks rows already carrying an
        // "embedded:" address: a switch to it asked for durable copies, and
        // a re-derived row leaves with a copy. A re-derivation that FAILS
        // keeps the address (see processEntity) — the cursor is what keeps
        // that from looping.
        //
        // The other modes must NOT re-check them: the combined mode derives
        // an "embedded:" address for a file that carries its own picture —
        // the very condition the query selects on — so re-deriving it would
        // hand back the same row for ever and the sweep would never end.
        val includeEmbedded = mode == AlbumCoverStorageMode.PERMANENT
        // The rows stamped with the checked-and-none sentinel mean "no
        // cover found under the mode that was in force", not "no cover,
        // ever": a mode switch asks for them to be checked again, or a
        // song with no cover under one mode would keep none under the
        // next (the remote cover, a copy - the old mode may simply not
        // have had it).
        val includeChecked = runCatching { preference.modeChangedSinceApplied() }
            .getOrDefault(false)
        // The walk itself is a keyset cursor (audit F2, 2026-12-10): every
        // page asks for ids AFTER the highest one this run has processed,
        // so the candidate set shrinking under the walk — a row stamped
        // with a real address leaves the set and everything behind it
        // shifts forward — can never park an unvisited row inside a span
        // the offset already skipped. Every candidate is delivered exactly
        // once; a row that keeps matching after its stamp (the "" sentinel
        // re-stamped "", a kept "embedded:" address) is stamped once and
        // the cursor moves past it.
        var lastId = 0L
        while (true) {
            val batch = libraryArtDao.getTracksNeedingDownloadedArtAfter(
                afterId = lastId,
                limit = BATCH_SIZE,
                includeEmbedded = includeEmbedded,
                includeChecked = includeChecked,
            )
            if (batch.isEmpty()) {
                // A mode switch that landed while this pass ran must not be
                // recorded as applied (audit A6): the rows this pass stamped
                // under the OLD mode have not been re-checked under the new
                // one. Only mark when the mode this pass ran under is still
                // the mode in force.
                val modeStillInForce =
                    runCatching { coverPolicy.mode() }.getOrDefault(mode) == mode
                if (modeStillInForce) {
                    runCatching { preference.markApplied(mode) }
                        .onFailure { e -> Log.w(TAG, "recording the applied cover mode failed: " + e.message) }
                }
                return Result.success()
            }
            for (entity in batch) {
                // A failed stamp write leaves the row unstamped, so the run
                // stops and WorkManager's backoff retries instead of this
                // loop spinning on it; the retried run walks from the
                // library's head, and every row stamped before the failure
                // stays stamped.
                if (!processEntity(entity, mode)) return Result.retry()
            }
            // Rows are delivered in id order, so the batch's highest id is
            // exactly the cursor's next position.
            lastId = batch.last().id
        }
    }

    /** Returns false only when the row's stamp write failed (see [stamp]). */
    private suspend fun processEntity(entity: TrackEntity, mode: AlbumCoverStorageMode): Boolean {
        val pathString = entity.filePath ?: return stamp(entity.id, null)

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
                    return stamp(entity.id, EmbeddedArtSource.uriFor(pathString))
                AlbumCoverStorageMode.PERMANENT ->
                    coverStore.save(embedded)?.let { path -> return stamp(entity.id, path) }
            }
        }

        // Rung 2: the remote cover, through the same fetch/dedup rules the
        // download pipeline uses. Offline this resolves to null. The
        // read-from-audio-files mode skips it entirely: nothing it resolves
        // would be written anywhere, and the row's URL still draws online.
        if (mode == AlbumCoverStorageMode.ORIGINAL) return stamp(entity.id, null)
        val fromUrl = entity.albumArtUrl?.takeIf { it.isNotBlank() }?.let { url ->
            runCatching { albumArtCache.resolveArt(entity.toDomain()) }
                .onFailure { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.w(TAG, "art resolve failed for ${entity.id}: ${e.message}")
                }
                .getOrNull()
        }?.let { art -> runCatching { albumArtCache.persistArtFile(art) }.getOrNull() }
        // A re-derivation that failed on both rungs (the file unreadable
        // right now, no network for the remote one) must not erase a
        // working `embedded:` address the row already carried — it was
        // re-selected by [includeEmbedded] precisely because it draws.
        // Stamping the checked-and-none sentinel here would park the row
        // coverless until the next release's sweep (audit A5); the address
        // stays, the cursor keeps the walk moving, and the next mode
        // switch or release tries again.
        if (fromUrl == null && EmbeddedArtSource.isEmbedded(entity.albumArtPath)) {
            return stamp(entity.id, entity.albumArtPath)
        }
        return stamp(entity.id, fromUrl)
    }

    /**
     * Writes [path] on the row — a cover's address (a durable copy's
     * absolute path, or an `embedded:` address into the row's own audio
     * file), or `""` when null: "checked, and none obtainable this pass"
     * (keeps the batch query moving; retried wholesale on the next app
     * version). Returns false only when the write itself failed (disk full,
     * a locked database): the caller ends the run with [Result.retry]
     * rather than loop over the row it could not stamp. Cancellation is
     * never swallowed.
     */
    private suspend fun stamp(trackId: Long, path: String?): Boolean =
        try {
            trackDao.setAlbumArtPath(trackId, path ?: "")
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "setAlbumArtPath failed for $trackId: ${e.message}")
            false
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
