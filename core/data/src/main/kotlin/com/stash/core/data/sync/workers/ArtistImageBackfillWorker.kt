package com.stash.core.data.sync.workers

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.stash.core.common.ArtUrlUpgrader
import com.stash.core.common.primaryArtist
import com.stash.core.data.db.dao.ArtistImageDao
import com.stash.core.data.db.entity.ArtistImageEntity
import com.stash.core.data.prefs.LibraryScopePreference
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.sync.files.ArtistPhotoStore
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.model.ArtistPhotoResolution
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.util.concurrent.TimeUnit

/**
 * Background backfill that resolves the official artist photo for every
 * artist shown on the Library Artists tab.
 *
 * ## Why
 * Before this worker, the Artists tab rendered album art (or a gradient
 * initial) for every artist — there was no source of *artist* images. YT
 * Music's artists search returns the official avatar, so this worker walks
 * the distinct artist credits in `tracks`, collapses them to their primary
 * act ([primaryArtist], matching the Library regroup), and stores each
 * resolved avatar in the `artist_images` table. The Library then renders
 * photo → album-art proxy → gradient initial, in that order.
 *
 * A URL alone is dead offline, so every resolved avatar is also DOWNLOADED
 * to a durable file ([ArtistPhotoStore], recorded in `image_path`) and the
 * file pass below backfills the rows the URL-only era resolved — offline,
 * the Artists tab and the artist pages keep their photos instead of
 * falling back to album art.
 *
 * ## Idempotency / sentinel
 * Only a GENUINE "no avatar" answer stamps the permanent sentinel: a row with
 * NULL `image_url` + a stamp means the API answered and had no photo, so that
 * name is never re-polled. Transient failures (rate limit, DNS blip, InnerTube
 * 5xx) write NOTHING — the name stays in the candidate set and is re-picked
 * on the next pass, mirroring `ArtBackfillWorker`'s still-blank retry guard.
 *
 * ## Scheduling & throttling
 * Enqueued once per install from [StashApplication] (`KEEP`) and re-fired
 * after each sync (`KEEP`), so newly-synced artists are picked up. A `KEEP`
 * re-fire never pre-empts a running pass: a sync that finishes mid-backfill
 * lets the current pass drain instead of restarting from the top. Each run
 * handles [BATCH_SIZE] names at ~[REQUEST_INTERVAL_MS]ms apart to stay well
 * under InnerTube's rate limits. A large library fills over several syncs —
 * at 150 artists per pass an 860-artist library takes ~6 runs — so a
 * half-filled grid on first launch is expected, not a bug. Network is gated
 * to UNMETERED so a full library walk (~hundreds of small searches) never
 * burns cellular data.
 */
@HiltWorker
class ArtistImageBackfillWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val artistImageDao: ArtistImageDao,
    private val ytMusicApiClient: YTMusicApiClient,
    private val artistPhotoStore: ArtistPhotoStore,
    private val streamingPreference: StreamingPreference,
    private val libraryScopePreference: LibraryScopePreference,
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val TAG = "ArtistImgBackfill"
        private const val WORK_NAME = "stash_artist_image_backfill"
        private const val BATCH_SIZE = 150
        private const val REQUEST_INTERVAL_MS = 400L

        /**
         * Schedule the artist-photo backfill. `KEEP`: a queued or running pass
         * is left alone, so a re-launch before the worker completes is a no-op.
         */
        fun enqueueOneTime(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .build()
            val work = OneTimeWorkRequestBuilder<ArtistImageBackfillWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.KEEP,
                work,
            )
        }

        /**
         * Post-sync re-fire. `KEEP` so a sync finishing mid-backfill lets the
         * running pass complete instead of restarting it from the top; newly-
         * synced artists are drained by this and later passes. (Same policy as
         * [enqueueOneTime] — the two share [WORK_NAME].)
         */
        fun enqueueAfterSync(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .build()
            val work = OneTimeWorkRequestBuilder<ArtistImageBackfillWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.KEEP,
                work,
            )
        }
    }

    override suspend fun doWork(): Result {
        // Durable photo files first: rows the URL-only era resolved, and any
        // whose inline download hit a transient failure. Same batch-and-pace
        // shape as the resolution pass below.
        backfillPhotoFiles()

        // Names already resolved OR marked unresolvable (NULL image + stamp).
        // Case-insensitive: the PK is COLLATE NOCASE, so the lowercase set
        // dedupes a case-variant credit against an already-attempted name.
        val observed = artistImageDao.observedNames()
            .map { it.lowercase() }
            .toHashSet()

        // Distinct raw track credits → primary acts, matching exactly what the
        // Artists tab groups by — a photo keyed on the displayed name is a
        // clean 1:1 lookup for the UI. The tab follows the Download switch
        // (Stream only lists every song's artist, Download the downloaded
        // ones), so the candidate set does too; batch and pacing are unchanged.
        // Its "In your library" filter applies in Stream only, as in
        // MusicRepositoryImpl.libraryScope.
        val streamOnly = streamingPreference.current()
        val missing = artistImageDao.distinctArtistNames(
            includeNotDownloaded = streamOnly,
            libraryOnly = streamOnly && libraryScopePreference.current(),
        )
            .asSequence()
            .map { it.primaryArtist() }
            .filter { it.isNotBlank() && it.lowercase() !in observed }
            .distinctBy { it.lowercase() }
            .toList()

        if (missing.isEmpty()) {
            Log.d(TAG, "no artists need a photo")
            return Result.success()
        }

        var filled = 0
        var unresolved = 0
        var failed = 0
        var processed = 0
        val batch = mutableListOf<ArtistImageEntity>()

        for (name in missing.take(BATCH_SIZE)) {
            if (isStopped) break
            val resolution = try {
                ytMusicApiClient.resolveArtistPhoto(name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "resolveArtistPhoto($name) failed: ${e.message}")
                failed++
                continue
            }
            processed++
            when (resolution) {
                is ArtistPhotoResolution.Resolved -> {
                    val url = ArtUrlUpgrader.upgrade(resolution.avatarUrl?.takeIf { it.isNotBlank() })
                    // The durable copy is taken while the URL is fresh — the
                    // file is what the UI reads offline. A transient failure
                    // leaves the row URL-only for the file pass to retry; a
                    // permanent one stamps the checked-and-none sentinel.
                    batch += ArtistImageEntity(
                        artistName = name,
                        imageUrl = url,
                        attemptedAt = System.currentTimeMillis(),
                        imagePath = url?.let { downloadPhotoFile(name, it) },
                    )
                    if (resolution.avatarUrl.isNullOrBlank()) unresolved++ else filled++
                }
                ArtistPhotoResolution.NoAvatar -> {
                    // API answered and had no artist — a genuine no-photo,
                    // stamped so it is never re-polled.
                    batch += ArtistImageEntity(
                        artistName = name,
                        imageUrl = null,
                        attemptedAt = System.currentTimeMillis(),
                    )
                    unresolved++
                }
                ArtistPhotoResolution.Failed -> {
                    // API did not answer (network / 5xx / rate limit). Write
                    // nothing — the name stays missing and is retried next pass.
                    failed++
                }
            }
            // Rate limit — one YT Music search per candidate.
            delay(REQUEST_INTERVAL_MS)
        }

        // One transactional write for the whole pass so observers re-emit once.
        if (batch.isNotEmpty()) artistImageDao.upsertAll(batch)

        Log.i(
            TAG,
            "artist-photo backfill: processed=$processed filled=$filled " +
                "unresolved=$unresolved failed=$failed remaining=${(missing.size - processed).coerceAtLeast(0)}",
        )

        // Every candidate in this pass failed to get any response from the API
        // — the whole batch was a transient failure (rate limit, DNS blip,
        // InnerTube 5xx). Retry with WorkManager's exponential backoff
        // (set in the request builders above) instead of waiting for the next
        // app-launches / post-sync re-fire.
        if (batch.isEmpty() && failed > 0) return Result.retry()

        return Result.success()
    }

    /**
     * One pass of durable photo downloads for
     * [ArtistImageDao.rowsNeedingPhotoFile]: the rows resolved before the
     * store existed, and any whose inline download hit a transient failure.
     * Every row leaves either its file's path or the "" checked-and-none
     * sentinel — a transient failure is the only outcome that leaves a row
     * pending — so the sweep terminates, and dead URLs are never re-fetched.
     * Paced like the resolution pass (the images come from a CDN, not
     * InnerTube, but the pace is a politeness floor, not a ceiling).
     */
    private suspend fun backfillPhotoFiles() {
        val pending = artistImageDao.rowsNeedingPhotoFile(BATCH_SIZE)
        if (pending.isEmpty()) return
        val stamped = mutableListOf<Pair<String, String>>()
        for (row in pending) {
            if (isStopped) break
            val url = row.imageUrl ?: continue
            when (val result = artistPhotoStore.save(row.artistName, url)) {
                is ArtistPhotoStore.Result.Saved -> stamped += row.artistName to result.path
                ArtistPhotoStore.Result.Permanent -> stamped += row.artistName to ""
                ArtistPhotoStore.Result.Transient -> Unit
            }
            delay(REQUEST_INTERVAL_MS)
        }
        if (stamped.isNotEmpty()) artistImageDao.setImagePaths(stamped)
        Log.i(TAG, "artist-photo files: pending=${pending.size} stamped=${stamped.size}")
    }

    /**
     * What a resolution's download records on the row: the file's path, the
     * "" checked-and-none sentinel, or nothing at all when the failure was
     * transient (the file pass retries on a later run).
     */
    private suspend fun downloadPhotoFile(name: String, url: String): String? =
        when (val result = artistPhotoStore.save(name, url)) {
            is ArtistPhotoStore.Result.Saved -> result.path
            ArtistPhotoStore.Result.Permanent -> ""
            ArtistPhotoStore.Result.Transient -> null
        }
}