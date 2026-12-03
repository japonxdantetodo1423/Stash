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
import com.stash.core.data.db.dao.TrackDao
import com.stash.data.download.files.EmbeddedPictureReader
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.runBlocking
import java.io.FileNotFoundException

/**
 * The system's read-only window onto `embedded:` covers (#928): the media
 * notification, Android Auto and every other ContentResolver client cannot
 * open an `embedded:` address — it points INTO a row's own audio file by a
 * convention only this app's image loader understands — so the
 * media-session builders (PlayerRepositoryImpl, AutoBrowse) swap such an
 * address for `content://com.stash.app.embeddedart/art/<trackId>` and the
 * bytes flow through here instead. Registered app-wide in the manifest.
 *
 * **Serves one thing only:** the embedded picture of a downloaded row,
 * looked up by id. Nothing else is reachable through it — no directory
 * listing, no arbitrary paths — and it is entirely read-only. Exported
 * because the surfaces it serves run in other processes (system UI, the
 * car); in-app readers (Media3's bitmap loader, Coil) go through the same
 * URIs with no permission needed.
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
        entryPoint = runCatching {
            EntryPointAccessors.fromApplication(app.applicationContext, EmbeddedArtEntryPoint::class.java)
        }.getOrNull()
        return true
    }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? {
        if (mode != "r") throw FileNotFoundException("Read-only provider: $mode")
        val bytes = artBytes(uri) ?: throw FileNotFoundException("No embedded picture for $uri")
        // The bytes live in memory (MediaMetadataRetriever hands them over as
        // one array), so they cross Binder through a pipe — the canonical
        // ContentProvider pattern for in-memory data. The pipe's end comes
        // back as a bare ParcelFileDescriptor; wrapped as an AssetFileDescriptor
        // of unknown length (a stream, not a seekable file).
        val pipe = openPipeHelper(
            uri,
            sniff(bytes),
            null,
            bytes,
            ContentProvider.PipeDataWriter<ByteArray> { pipeEnd, _, _, _, data ->
                ParcelFileDescriptor.AutoCloseOutputStream(pipeEnd).use { it.write(data) }
            },
        )
        return AssetFileDescriptor(pipe, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    override fun getType(uri: Uri): String? = artBytes(uri)?.let(::sniff)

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
        val trackId = trackIdOf(uri) ?: throw FileNotFoundException("No track for $uri")
        val columns: Array<String> = when (val requested = projection) {
            null -> arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            else -> arrayOf(*requested)
        }
        return MatrixCursor(columns).apply {
            addRow(
                columns.map { column ->
                    when (column) {
                        OpenableColumns.DISPLAY_NAME -> "stash-embedded-cover-$trackId"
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
     * The embedded picture the uri's row points at: the row's own audio
     * file, read with the same [EmbeddedPictureReader] the backfill and the
     * Coil fetcher use — one pipeline, one set of quirks. Room calls are
     * suspend, and a provider method runs on a binder thread, so the tiny
     * lookup blocks it briefly.
     */
    private fun artBytes(uri: Uri): ByteArray? {
        val trackId = trackIdOf(uri) ?: return null
        val point = entryPoint ?: return null
        val track = runBlocking {
            runCatching { point.trackDao().getById(trackId) }.getOrNull()
        } ?: return null
        val audioPath = track.filePath?.takeIf { it.isNotBlank() } ?: return null
        return point.pictureReader().read(audioPath)
    }

    /** The picture's format, from its magic bytes — JPEG by default (the overwhelmingly common embedded format). */
    private fun sniff(bytes: ByteArray): String = when {
        bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "image/jpeg"
        bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() -> "image/png"
        bytes.size >= 12 && bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() -> "image/webp"
        else -> "image/jpeg"
    }

    private companion object {
        const val PATH_ART = "art"
    }
}
