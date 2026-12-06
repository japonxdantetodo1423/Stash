package com.stash.app

import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import com.stash.core.model.EmbeddedArtSource
import com.stash.data.download.files.EmbeddedPictureReader
import okio.Buffer
import okio.FileSystem
import java.io.FileNotFoundException

/**
 * Draws a cover addressed INTO a downloaded audio file (`embedded:<path>`,
 * [EmbeddedArtSource] — the address the "Read from audio files" and
 * "Embedded picture, copy as backup" storage modes record, #928): the
 * picture embedded in the file's own tags, read with the same
 * [EmbeddedPictureReader] the downloaded-art backfill mines files with.
 *
 * Registered app-wide in [CoilConfiguration], so every Coil surface —
 * library rows, Now Playing, the ambient palette, the widget — draws these
 * addresses through the one pipeline, and Coil's memory cache keeps a
 * decoded copy per address, so a cover already on screen costs no re-read
 * (the request's data is the address itself, which is what Coil keys the
 * cache on in this shape). The read is IO-bound and runs on Coil's
 * dispatchers, never the UI thread.
 *
 * ## The fallback rung
 * The address only ever promised a picture because the file carried one
 * when it was stamped. The file can move, its SAF grant can be revoked,
 * the read can fail transiently — and the row should not go blank for any
 * of those. So a read that comes back empty hands the row to [Fallback]:
 * the row's own remote cover, fetched online and served as a network
 * result. Offline, or for a row with no remote cover either, the fetch
 * fails as it always did — the row shows its placeholder, and Coil does
 * not cache failures, so a later successful read is not served stale.
 */
class EmbeddedArtFetcher private constructor(
    private val data: String,
    private val reader: EmbeddedPictureReader,
    private val fallback: Fallback?,
) : Fetcher {

    /**
     * The row's other cover, when the audio file's own picture cannot be
     * read. Implemented by [EmbeddedArtFallbackResolver] against the
     * row (by file path) and its `album_art_url`; returns null when there
     * is nothing to fall back to.
     */
    interface Fallback {
        suspend fun fetchReplacementFor(audioPathOrUri: String): FetchResult?
    }

    override suspend fun fetch(): FetchResult {
        val audioPath = EmbeddedArtSource.audioPathOf(data)
        val bytes = reader.read(audioPath)
        if (bytes != null) {
            // The bytes are already on the device in the row's own audio file:
            // this is a local read, not a cache hit and never a network one.
            return SourceFetchResult(
                source = ImageSource(source = Buffer().write(bytes), fileSystem = FileSystem.SYSTEM),
                mimeType = null,
                dataSource = DataSource.DISK,
            )
        }
        // No picture to read — the file moved, its grant was revoked, or it
        // carries none any more. The row's remote cover is the last rung;
        // null (no fallback, or none configured) fails the fetch and shows
        // the placeholder, exactly as before the fallback existed.
        return fallback?.fetchReplacementFor(audioPath)
            ?: throw FileNotFoundException("no embedded picture in $audioPath")
    }

    /** Claims exactly the `embedded:` addresses; every other model passes through untouched. */
    class Factory(
        private val reader: EmbeddedPictureReader,
        private val fallback: Fallback? = null,
    ) : Fetcher.Factory<String> {
        override fun create(data: String, options: Options, imageLoader: ImageLoader): Fetcher? =
            if (EmbeddedArtSource.isEmbedded(data)) EmbeddedArtFetcher(data, reader, fallback) else null
    }
}
