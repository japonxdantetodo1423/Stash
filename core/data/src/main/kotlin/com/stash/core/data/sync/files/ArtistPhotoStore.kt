package com.stash.core.data.sync.files

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * The durable photo files of the Library's artists, in their own directory:
 * `filesDir/artist_photos/`. A file is named by the artist's name (lowercased,
 * SHA-1 — the same COLLATE NOCASE key `artist_images` rows live by), and the
 * row records its absolute path in `artist_images.image_path`.
 *
 * **Why a file at all.**
 * [com.stash.core.data.sync.workers.ArtistImageBackfillWorker] resolves each
 * artist's official avatar to a URL and the UI renders it through Coil — dead
 * without a connection, so offline every Artists-tab card, artist page and
 * recap row fell back to album art. A copy under `filesDir/` is durable
 * storage Android does not clear under storage pressure, the same home the
 * downloaded covers (`filesDir/downloaded_art/`) and the scanned songs'
 * covers already use.
 *
 * **Size.** An avatar is tens of kilobytes; a few hundred artists are a few
 * megabytes, so — like those stores — there is no eviction: the folder grows
 * with the artist set and never past it. The only guard is [MAX_BYTES] per
 * fetch, so a misbehaving URL cannot turn the store into a dump.
 */
@Singleton
class ArtistPhotoStore @VisibleForTesting internal constructor(
    private val dir: File,
    private val httpClient: OkHttpClient,
) {

    @Inject
    constructor(@ApplicationContext context: Context, httpClient: OkHttpClient) :
        this(File(context.filesDir, DIR_NAME), httpClient)

    /** What [save] concluded about one URL — the worker records it on the row. */
    sealed interface Result {

        /** The bytes are on file; [path] is what `artist_images.image_path` records. */
        data class Saved(val path: String) : Result

        /** The fetch failed in a way that may heal (offline, DNS blip, 5xx) — retry later. */
        data object Transient : Result

        /** The fetch failed for good (4xx, not an image) — stamp the checked-and-none sentinel. */
        data object Permanent : Result
    }

    /** The file [artistName]'s photo lives at — one per artist, case-insensitively. */
    internal fun fileFor(artistName: String): File =
        File(dir, "$PREFIX${sha1(artistName.lowercase())}.$EXTENSION")

    /**
     * Downloads [url] and files it as [artistName]'s photo. Never throws for
     * fetch or write problems — the caller decides from [Result] what, if
     * anything, to record on the row. A write failure is [Result.Transient]:
     * a full disk can empty again; the URL is retried by the next file pass.
     */
    suspend fun save(artistName: String, url: String): Result = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext Result.Permanent
        try {
            val request = Request.Builder().url(url).build()
            httpClient.newCall(request).execute().use { response ->
                val contentType = response.header("Content-Type")
                when {
                    !response.isSuccessful && response.code >= 500 -> Result.Transient
                    !response.isSuccessful -> Result.Permanent
                    contentType != null && !contentType.startsWith("image/", ignoreCase = true) ->
                        // The CDN answered, but not with a picture (an HTML
                        // error page, say): that URL will never serve one.
                        Result.Permanent
                    response.header("Content-Length")?.toLongOrNull()?.let { it > MAX_BYTES } == true ->
                        Result.Permanent
                    else -> {
                        val bytes = response.body?.bytes()
                        when {
                            bytes == null || bytes.isEmpty() -> Result.Permanent
                            bytes.size > MAX_BYTES -> Result.Permanent
                            else -> write(fileFor(artistName), bytes)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // IOException (offline, DNS, timeout) and friends may heal.
            Log.w(TAG, "photo fetch failed: ${e.javaClass.simpleName}")
            Result.Transient
        }
    }

    /** Whole or not at all: to a temp name, then an atomic replace, as the cover stores do. */
    private fun write(file: File, bytes: ByteArray): Result = try {
        dir.mkdirs()
        val tmp = File(dir, "${UUID.randomUUID()}.tmp")
        try {
            tmp.writeBytes(bytes)
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
        Result.Saved(file.absolutePath)
    } catch (e: Exception) {
        Log.w(TAG, "photo save failed: ${e.javaClass.simpleName}")
        Result.Transient
    }

    private fun sha1(text: String): String =
        MessageDigest.getInstance("SHA-1").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }

    companion object {
        /** In `filesDir`, next to `downloaded_art` and `scanned_art`. */
        const val DIR_NAME = "artist_photos"

        const val PREFIX = "photo_"

        /**
         * The bytes are whatever the CDN serves, not re-encoded, so the
         * extension says nothing about the format — Coil decodes by content.
         */
        private const val EXTENSION = "img"

        /** An avatar is tens of KB; anything past this is not an avatar. */
        const val MAX_BYTES = 5 * 1024 * 1024

        private const val TAG = "ArtistPhotoStore"
    }
}
