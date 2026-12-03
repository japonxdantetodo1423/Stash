package com.stash.data.download.files

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads the album-art picture embedded in an audio file — the offline source
 * of truth for a track's cover. The downloaded-art backfill mines it first:
 * the bytes are already on the device, no network round-trip, and they are
 * exactly what the file's own tags carry.
 *
 * Works for plain library files and for SAF rows alike: a `content://` path
 * opens through the resolver, the same way the scanned-songs scan reads its
 * files ([com.stash.feature.library.allsongs.AllSongsScanner.readArt]).
 *
 * Extracted as its own class so the backfill worker can take a fake in unit
 * tests — [MediaMetadataRetriever] is a stub there.
 */
@Singleton
class EmbeddedPictureReader @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    /**
     * The embedded picture's bytes, or null when the file has none or can't
     * be opened right now.
     *
     * Suspend, and on the IO dispatcher: [MediaMetadataRetriever] reads the
     * file's tags, which is blocking work — it must not run on a CPU
     * thread (the download path, the backfill worker) or on the UI thread
     * (the Coil fetcher).
     */
    suspend fun read(pathOrUri: String): ByteArray? = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            if (pathOrUri.startsWith("content://")) {
                retriever.setDataSource(context, Uri.parse(pathOrUri))
            } else {
                retriever.setDataSource(pathOrUri)
            }
            retriever.embeddedPicture
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "embedded picture read failed for ${pathOrUri.substringAfterLast('/')}: ${e.javaClass.simpleName}")
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    companion object {
        private const val TAG = "EmbeddedArtReader"
    }
}
