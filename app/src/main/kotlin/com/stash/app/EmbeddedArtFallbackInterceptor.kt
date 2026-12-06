package com.stash.app

import coil3.intercept.Interceptor
import coil3.request.ImageResult
import com.stash.core.model.EmbeddedArtSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toOkioPath

/**
 * The display fallback for an `embedded:` cover address (#928 storage modes).
 *
 * The address points into the row's own audio file, and the stamped row is
 * trusted: the backfill reads the picture back before stamping (6d374c1), so
 * a freshly stamped address is live. But the world moves under the row — the
 * file is moved or renamed, a scan's SAF grant is revoked, the storage is
 * unmounted — and then every mode that records the embedded address ("Read
 * from audio files", "Embedded picture, copy as backup") shows that song
 * without a cover even though the row still carries a remote URL.
 *
 * So the one place every cover request passes through — the app-wide image
 * loader — gets one cheap gate: for an `embedded:` address whose audio file
 * is GONE, the request is re-pointed at the row's remote URL before any
 * fetch runs, and the network fetcher draws it as any other URL. The file's
 * existence is one stat on the IO dispatcher; the DB lookup happens only on
 * the failure path. A live file proceeds untouched: the embedded picture is
 * the honest offline answer, and [EmbeddedArtFetcher] keeps serving it.
 *
 * SAF `content://` rows are skipped by the stat — a document id is not a
 * filesystem path — and fall to the reader, which resolves them itself; a
 * revoked grant there surfaces as a failed fetch and the row's placeholder,
 * unchanged from before.
 */
class EmbeddedArtFallbackInterceptor(
    /** The row's remote cover URL, resolved by address; null keeps the placeholder. */
    private val remoteUrlForEmbedded: suspend (address: String) -> String?,
) : Interceptor {

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val data = request.data as? String
        if (data == null || !EmbeddedArtSource.isEmbedded(data)) return chain.proceed(request)
        val audioPath = EmbeddedArtSource.audioPathOf(data)
        // A document id is not a filesystem path: nothing to stat, no honest
        // answer about existence — let the reader resolve it or fail.
        if (audioPath.startsWith("content://")) return chain.proceed(request)
        val fileGone = withContext(Dispatchers.IO) {
            runCatching { !FileSystem.SYSTEM.exists(audioPath.toOkioPath()) }
                .getOrDefault(false)
        }
        if (!fileGone) return chain.proceed(request)
        val remoteUrl = runCatching { remoteUrlForEmbedded(data) }.getOrNull()
            ?: return chain.proceed(request)
        return chain.withRequest(request.newBuilder().data(remoteUrl).build()).proceed()
    }
}
