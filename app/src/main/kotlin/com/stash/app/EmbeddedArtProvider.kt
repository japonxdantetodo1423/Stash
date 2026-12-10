package com.stash.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Log
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.model.EmbeddedArtSource
import com.stash.data.download.files.EmbeddedPictureReader
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap

/**
 * The system's read-only window onto `embedded:` covers (#928): the media
 * notification, Android Auto and every other ContentResolver client cannot
 * open an `embedded:` address — it points INTO a row's own audio file by a
 * convention only this app's image loader understands — so the system's
 * artwork loads swap such an address for one of the two shapes served here:
 *
 *  - `content://<applicationId>.embeddedart/art/<trackId>` — the row's own
 *    picture, looked up by id ([EmbeddedArtSource.systemArtUriFor], what the
 *    media-session builders build for browse surfaces), or
 *  - `content://<applicationId>.embeddedart/embedded/<audio path>` — the same
 *    bytes straight from the audio file the address names, what the session's
 *    bitmap loader re-points an `embedded:` artwork uri at when the item's
 *    metadata carries the row's own address (no id lookup needed).
 *
 * Registered app-wide in the manifest, under the build's own package name, so
 * the debug APK and the official app can be installed side by side.
 *
 * **Serves one thing only:** the embedded picture of a downloaded row's own
 * audio file — by id or by the file path that file is recorded under, and
 * the path shape is verified against the library before anything is read
 * (an exported provider is not a filesystem oracle). Nothing
 * else is reachable through it — no directory listing, no arbitrary file
 * reads: a `/embedded/` request is answered with the picture tags of exactly
 * the one audio file named — and only when that file is the file of a row
 * Stash itself downloaded — the same read the app's own image loader would
 * make — and it is entirely read-only. Exported because the surfaces it
 * serves run in other processes (system UI, the car); in-app readers (Media3's
 * bitmap loader, Coil) go through the same URIs with no permission needed.
 *
 * A row that is gone, carries no file, or whose file has no picture (or
 * cannot be opened right now) answers 404 — the system surface then shows
 * no artwork for it, exactly as it did before the provider existed.
 */
class EmbeddedArtProvider : ContentProvider() {

    /** ContentProviders are created by the system, so Hilt comes in through an entry point. */
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface EmbeddedArtEntryPoint {
        fun trackDao(): TrackDao
        fun pictureReader(): EmbeddedPictureReader
    }

    private var entryPoint: EmbeddedArtEntryPoint? = null

    override fun onCreate(): Boolean {
        val app = context ?: return false
        // The provider is created BEFORE the application's onCreate (the
        // system installs the providers right after attaching the context),
        // so the package name is recorded here too: the addresses the
        // media-session builders and the session's bitmap loader build must
        // match the authority this provider answers to, whichever runs first.
        EmbeddedArtSource.setSystemArtPackageName(app.packageName)
        entryPoint = runCatching {
            EntryPointAccessors.fromApplication(app.applicationContext, EmbeddedArtEntryPoint::class.java)
        }.getOrNull()
        return true
    }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? {
        if (mode != "r" && mode != "rt") throw FileNotFoundException("Read-only provider: $mode")
        // The bytes live in memory (MediaMetadataRetriever hands them over as
        // one array), so they cross Binder through a pipe — the canonical
        // ContentProvider pattern for in-memory data. The pipe's end comes
        // back as a bare ParcelFileDescriptor; wrapped as an AssetFileDescriptor
        // of unknown length (a stream, not a seekable file).
        //
        // The picture is read INSIDE the writer, not before it: the writer
        // runs on the provider's own thread, so a caller in another process
        // (the system UI, Android Auto) is never blocked by the tag read.
        // Reading it here, in openAssetFile, blocked the caller's thread for
        // as long as the file took to read — an ANR in somebody else's app.
        val pipe = openPipeHelper(
            uri,
            MIME_JPEG,
            null,
            null,
            ContentProvider.PipeDataWriter<ByteArray> { pipeEnd, _, _, _, _ ->
                // Anything thrown here would escape the framework's writer
                // thread and take the whole app process down (the system UI
                // that asked for the picture would crash with it). A failed
                // picture is simply an empty one.
                try {
                    val bytes = artBytes(uri)
                    if (bytes != null) {
                        // The real format, remembered for the next getType() call.
                        // The map stays small: the formats of the last
                        // few pictures are enough to answer getType().
                        if (mimeTypes.size > MAX_MIME_ENTRIES) mimeTypes.clear()
                        mimeTypes[mimeKeyOf(uri)] = mimeTypeOf(bytes)
                        ParcelFileDescriptor.AutoCloseOutputStream(pipeEnd).use { it.write(bytes) }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "embedded cover not served: " + e.javaClass.simpleName)
                }
            },
        )
        return AssetFileDescriptor(pipe, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    /**
     * The picture's format. The bytes are NOT read here: they live
     * inside the audio file, so answering would mean reading them — twice
     * for every artwork (once for the type, once for the image) and on the
     * caller's thread, which is how the system UI ended up with an ANR.
     * The format learned when the picture was read is remembered (by uri,
     * so the `/embedded/` shape learns it too, not just `/art/<id>`), and
     * JPEG — the format Stash embeds — is the answer until then. A decoder
     * sniffs the magic bytes anyway.
     */
    override fun getType(uri: Uri): String? =
        mimeTypes[mimeKeyOf(uri)] ?: MIME_JPEG

    /**
     * [ContentResolver.openFileDescriptor] clients — some launchers and
     * Wear surfaces — come through here rather than openTypedAssetFile.
     * Same bytes, same rules, same 404s: the typed answer's descriptor,
     * handed back bare. Write modes are refused on the read-only principle.
     */
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (mode.contains('w') || mode.contains('r') && mode.contains('+')) {
            throw FileNotFoundException("Read-only provider: $mode")
        }
        return openTypedAssetFile(uri, MIME_ANY, null)?.parcelFileDescriptor
    }

    /**
     * Opens the picture for a client that asked for a type. Every image type
     * is accepted: the picture own format is only known once its bytes are
     * read, and a decoder sniffs the magic number anyway. Refusing a client
     * that asked for image/png because the answer might be a JPEG would
     * leave the surface with no artwork at all.
     */
    override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?): AssetFileDescriptor? {
        if (mimeTypeFilter == MIME_ANY || mimeTypeFilter.startsWith(MIME_IMAGE)) {
            return openAssetFile(uri, "r")
        }
        throw FileNotFoundException("Not an image: " + mimeTypeFilter)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        if (selection != null || selectionArgs != null) {
            throw IllegalArgumentException("Selections are not supported: only the whole record by uri")
        }
        // The row's existence is the answer; the picture's own bytes are only
        // handed out by open, so _SIZE stays unknown here (null), the way
        // documents providers serve streaming sizes.
        val trackId = trackIdOf(uri)
        val embeddedPath = embeddedPathOf(uri)
        if (trackId == null && embeddedPath == null) throw FileNotFoundException("No track for $uri")
        val columns: Array<String> = when (val requested = projection) {
            null -> arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            else -> arrayOf(*requested)
        }
        return MatrixCursor(columns).apply {
            addRow(
                columns.map { column ->
                    when (column) {
                        OpenableColumns.DISPLAY_NAME ->
                            if (embeddedPath != null) "stash-embedded-cover" else "stash-embedded-cover-$trackId"
                        else -> null
                    }
                },
            )
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("Read-only provider")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Read-only provider")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException("Read-only provider")

    /** The track id the uri addresses, or null when the uri is not one of ours. */
    private fun trackIdOf(uri: Uri): Long? {
        if (uri.pathSegments.firstOrNull() != PATH_ART) return null
        return uri.pathSegments.getOrNull(1)?.toLongOrNull()
    }

    /**
     * The audio file a `/embedded/<path>` request points at, or null when the
     * uri is not one of those. The loader percent-encodes the whole audio
     * address into one segment, and the framework hands path segments back
     * decoded, so this is the file's own path or `content://` document uri.
     */
    private fun embeddedPathOf(uri: Uri): String? {
        if (uri.pathSegments.firstOrNull() != PATH_EMBEDDED) return null
        return uri.pathSegments.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    /**
     * The embedded picture the uri points at: for a `/embedded/` request, the
     * named audio file read directly (no row lookup — the file is the
     * address); for an `/art/<id>` request, the row's own audio file, found by
     * id. Either way the read uses the same [EmbeddedPictureReader] the
     * backfill and the Coil fetcher use — one pipeline, one set of quirks.
     *
     * Suspend all the way down (Room lookup, tag read), and this runs on the
     * pipe's writer thread — a background thread of this process — so the
     * wait blocks nobody: the caller in another process already has its
     * end of the pipe and reads as the bytes arrive.
     *
     * Both halves are bounded ([ART_LOOKUP_TIMEOUT_MS], [ART_READ_TIMEOUT_MS]):
     * MediaMetadataRetriever has no timeout of its own, and a corrupted file
     * or a slow `content://` document would otherwise hold this pipe's
     * writer thread indefinitely — the calling surface's artwork request
     * never answers, and with several such rows one build can hold every
     * writer. A read that runs past its bound comes back as no picture: the
     * surface shows the row's placeholder, and the bytes still arrive for
     * every file that answers in time.
     */
    private fun artBytes(uri: Uri): ByteArray? {
        val point = entryPoint ?: return null
        // A /embedded/<path> request names the audio file itself. The
        // provider is exported, so that name is a caller-supplied string:
        // it is read only when it is the audio file of a row Stash itself
        // downloaded. An exported provider must not become a filesystem
        // oracle for paths the library never held (audit D1).
        embeddedPathOf(uri)?.let { audioPath ->
            // The gate is the row the library itself records: the file must
            // be the file_path of a row that is still a download. The
            // lookup is the same bounded one the /art/<id> shape uses.
            val row = runCatching {
                runBlocking {
                    withTimeoutOrNull(ART_LOOKUP_TIMEOUT_MS) {
                        point.trackDao().getByFilePath(audioPath)
                    }
                }
            }.getOrNull()
            return if (row?.isDownloaded == true) readEmbeddedPicture(point, audioPath) else null
        }
        val trackId = trackIdOf(uri) ?: return null
        val track = runCatching {
            runBlocking {
                withTimeoutOrNull(ART_LOOKUP_TIMEOUT_MS) {
                    point.trackDao().getById(trackId)
                }
            }
        }.getOrNull() ?: return null
        // The row must still BE a download (audit D2): a streaming row's id
        // is not a handle onto the app's files.
        if (!track.isDownloaded) return null
        val audioPath = track.filePath?.takeIf { it.isNotBlank() } ?: return null
        return readEmbeddedPicture(point, audioPath)
    }

    /**
     * The picture inside [audioPath]: bounded by [ART_READ_TIMEOUT_MS] on the
     * read and by [EmbeddedArtSource.MAX_ART_BYTES] on the answer — the
     * exported surface never hands a system client more than the cover
     * work's shared ceiling, whatever a corrupted file claims to carry
     * (audit E3).
     */
    private fun readEmbeddedPicture(point: EmbeddedArtEntryPoint, audioPath: String): ByteArray? =
        runCatching {
            runBlocking {
                withTimeoutOrNull(ART_READ_TIMEOUT_MS) {
                    point.pictureReader().read(audioPath)
                }
            }
        }.getOrNull()
            ?.takeIf { it.isNotEmpty() && it.size <= EmbeddedArtSource.MAX_ART_BYTES }

    /** The cache key a uri's learned format is remembered under. */
    private fun mimeKeyOf(uri: Uri): String =
        trackIdOf(uri)?.toString() ?: embeddedPathOf(uri) ?: uri.toString()

    private val mimeTypes = ConcurrentHashMap<String, String>()

    /** The image format the bytes carry, by their magic number. */
    private fun mimeTypeOf(bytes: ByteArray): String = when {
        bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> MIME_JPEG
        bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() -> MIME_PNG
        bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte() -> MIME_WEBP
        else -> MIME_JPEG
    }

    private companion object {
        const val TAG = "EmbeddedArtProvider"

        /** The row lookup inside [artBytes] gives up after this long. */
        const val ART_LOOKUP_TIMEOUT_MS = 3_000L

        /** The tag read inside [artBytes] gives up after this long. */
        const val ART_READ_TIMEOUT_MS = 10_000L

        /** Any type at all (the framework filter). */
        const val MIME_ANY = "*/*"

        /** Any image type (image/). */
        const val MIME_IMAGE = "image/"

        const val PATH_ART = "art"

        /** The path prefix of a by-file request: /embedded/<audio path>. */
        const val PATH_EMBEDDED = "embedded"

        /** The embedded format Stash writes (and what the system decodes it as). */
        const val MIME_JPEG = "image/jpeg"
        const val MIME_PNG = "image/png"
        const val MIME_WEBP = "image/webp"

        /** How many pictures formats are remembered before the map is dropped. */
        const val MAX_MIME_ENTRIES = 256
    }
}
