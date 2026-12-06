package com.stash.app

import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.SourceFetchResult
import com.stash.core.data.db.dao.TrackDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.FileSystem
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The app's half of [EmbeddedArtFetcher.Fallback] (#928): an
 * `embedded:` address whose audio file cannot be read (moved, grant
 * revoked, transient I/O) falls back to the row's own remote cover. The
 * row is found by file path — that is all the address carries — and its
 * `album_art_url` fetched through the same [OkHttpClient] every other
 * artwork request uses, so DNS, TLS and the connection pool are shared.
 *
 * A row with no remote cover (or a fetch that fails — offline above all)
 * returns null and the address fails as it did before the fallback
 * existed: placeholder, no cached failure, retried on the next read.
 */
@Singleton
class EmbeddedArtFallbackResolver @Inject constructor(
    private val trackDao: TrackDao,
    private val okHttp: OkHttpClient,
) : EmbeddedArtFetcher.Fallback {

    override suspend fun fetchReplacementFor(audioPathOrUri: String): FetchResult? {
        val url = try {
            trackDao.getByFilePath(audioPathOrUri)?.albumArtUrl
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null // A database we cannot read has no fallback to offer.
        } ?: return null
        if (url.isNullOrBlank()) return null
        // The fetch is a plain blocking GET on the IO dispatcher; the
        // coroutine's cancellation reaches the call, so a screen that goes
        // away mid-fetch does not hold the socket.
        val response = withContext(Dispatchers.IO) {
            val call = okHttp.newCall(Request.Builder().url(url).build())
            call.awaitEnqueued()
        }
        if (!response.isSuccessful) {
            response.close()
            return null
        }
        val body = response.body ?: return null
        // The bytes buffered, the same shape the embedded read itself
        // serves: the row's remote covers are the sizes every other artwork
        // request handles, and a buffered result is Coil's to
        // cache (memory and disk) under the address it was asked for.
        return try {
            val bytes = body.bytes()
            SourceFetchResult(
                source = ImageSource(source = Buffer().write(bytes), fileSystem = FileSystem.SYSTEM),
                mimeType = body.contentType()?.toString(),
                dataSource = DataSource.NETWORK,
            )
        } finally {
            runCatching { response.close() }
        }
    }

    /** [Call.execute] as a cancellable suspend: cancellation cancels the call. */
    private suspend fun Call.awaitEnqueued(): Response =
        suspendCancellableCoroutine { continuation ->
            enqueue(
                object : okhttp3.Callback {
                    override fun onFailure(call: Call, e: java.io.IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        continuation.resume(response)
                    }
                },
            )
            continuation.invokeOnCancellation { runCatching { cancel() } }
        }
}
