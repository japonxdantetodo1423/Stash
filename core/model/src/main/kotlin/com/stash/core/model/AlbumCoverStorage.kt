package com.stash.core.model

/**
 * Where a downloaded track's cover is kept offline (#928). One setting
 * (Library & Storage → Album cover storage) answers it for the whole app:
 * the download pipeline, the imported-file path and the downloaded-art
 * backfill all consult it before writing anything, so switching it only
 * changes where covers come from — never whether a row can show one.
 */
enum class AlbumCoverStorageMode {
    /**
     * A durable copy of every cover in `filesDir/downloaded_art/`
     * ([com.stash.data.download.files.DownloadedCoverStore]), independent
     * of the audio file. The behaviour the cover fix shipped with — now an
     * opt-in choice for users who want every cover duplicated on file.
     */
    PERMANENT,

    /**
     * The picture embedded in each downloaded audio file, addressed by
     * [EmbeddedArtSource] — no second copy of the bytes on disk. The
     * default: a fresh install reads covers from the audio files
     * themselves. A file without an embedded picture has no offline cover
     * (it keeps the remote URL online, exactly as before this fix).
     */
    ORIGINAL,

    /**
     * The embedded picture when the file carries one; a durable copy only
     * for files that don't, so every track keeps an offline cover while
     * nothing is duplicated that the file already holds.
     */
    COMBINED,
}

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
 * media surfaces (the notification, Android Auto) cannot open them as-is —
 * the media-session builders swap them for [systemArtUriFor], which the
 * app's read-only `EmbeddedArtProvider` serves to any ContentResolver
 * client. The address leaves with its audio file: deleting or replacing
 * the track drops it.
 */
object EmbeddedArtSource {
    const val PREFIX = "embedded:"

    /**
     * The suffix of the authority the app's `EmbeddedArtProvider` answers
     * to. The package name comes first and is the app's REAL one at runtime
     * (`com.stash.app` in a release build, `com.stash.app.debug` in a debug
     * build), so the manifest's `${applicationId}.embeddedart` and the
     * address built here are always the same string — and two builds
     * installed side by side never fight over one authority (a fixed
     * authority made the debug APK refuse to install next to the official
     * app with INSTALL_FAILED_CONFLICTING_PROVIDER).
     */
    const val SYSTEM_ART_AUTHORITY_SUFFIX = ".embeddedart"

    /**
     * The package name the provider's authority is built from. Set once at
     * startup from the application context; the fallback is the release
     * package, so an address built before the app started is still the
     * release one.
     */
    private const val DEFAULT_PACKAGE_NAME = "com.stash.app"

    @Volatile
    private var systemArtPackageName: String = DEFAULT_PACKAGE_NAME

    /**
     * Records the app's real package name, so the addresses built here match
     * the authority the manifest registered. Called once, from the
     * application's `onCreate`.
     */
    fun setSystemArtPackageName(packageName: String) {
        if (packageName.isNotBlank()) systemArtPackageName = packageName
    }

    /** The authority the app's `EmbeddedArtProvider` answers to right now. */
    val systemArtAuthority: String
        get() = systemArtPackageName + SYSTEM_ART_AUTHORITY_SUFFIX

    /** The address of the picture embedded in [audioPathOrUri] (a plain path or a `content://` row). */
    fun uriFor(audioPathOrUri: String): String = PREFIX + audioPathOrUri

    fun isEmbedded(albumArtPath: String?): Boolean =
        albumArtPath != null && albumArtPath.startsWith(PREFIX)

    /** The audio file the address points into; only meaningful when [isEmbedded]. */
    fun audioPathOf(albumArtPath: String): String = albumArtPath.removePrefix(PREFIX)

    /**
     * A `content://` URI for the same embedded picture that the system's
     * own loaders can read: the app's `EmbeddedArtProvider` serves the
     * bytes for `content://…/art/<trackId>`. System media surfaces (the
     * media notification, Android Auto) cannot open an [isEmbedded]
     * address — it points INTO the row's own audio file by a convention
     * only this app's image loader understands — so the media-session
     * builders swap such an address for this URI before handing the item
     * to Media3. The provider answers by track id: nothing but a
     * downloaded row's own embedded picture is reachable through it.
     */
    fun systemArtUriFor(trackId: Long): String = "content://$systemArtAuthority/$PATH_ART/$trackId"

    private const val PATH_ART = "art"
}
