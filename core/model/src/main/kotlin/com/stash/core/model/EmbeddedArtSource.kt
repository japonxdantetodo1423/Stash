package com.stash.core.model

/**
 * A cover address that points INTO a downloaded audio file: the picture
 * embedded in its own tags, written to `tracks.album_art_path` as
 * `"embedded:" + filePathOrUri` when [AlbumCoverStorageMode.ORIGINAL] or
 * [AlbumCoverStorageMode.COMBINED] resolved the cover to the file's own
 * art. The row then holds a working offline address with no second copy
 * of the bytes on disk.
 *
 * The app's image loader turns these into bitmaps (app
 * `EmbeddedArtFetcher`), so library rows, Now Playing, the ambient palette
 * and the widget all draw them through the same Coil pipeline. System
 * media surfaces cannot read them and skip to the remote URL — the same
 * way they treat the `""` checked-and-none sentinel. The address leaves
 * with its audio file: deleting or replacing the track drops it.
 */
object EmbeddedArtSource {
    const val PREFIX = "embedded:"

    /** The address of the picture embedded in [audioPathOrUri] (a plain path or a `content://` row). */
    fun uriFor(audioPathOrUri: String): String = PREFIX + audioPathOrUri

    fun isEmbedded(albumArtPath: String?): Boolean =
        albumArtPath != null && albumArtPath.startsWith(PREFIX)

    /** The audio file the address points into; only meaningful when [isEmbedded]. */
    fun audioPathOf(albumArtPath: String): String = albumArtPath.removePrefix(PREFIX)
}
