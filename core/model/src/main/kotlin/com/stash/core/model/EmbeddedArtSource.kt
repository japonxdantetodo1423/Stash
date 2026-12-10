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
 * media surfaces (the media notification, the system card, Android Auto)
 * cannot read them as-is — the media-session builders swap such an address
 * for [systemArtUriFor], which the app's read-only `EmbeddedArtProvider`
 * serves. The address leaves with its audio file: deleting or replacing
 * the track drops it.
 */
object EmbeddedArtSource {
    const val PREFIX = "embedded:"

    /**
     * The one byte ceiling every piece of the offline-cover work agrees on
     * (20 MiB): the HTTP fetch reads at most this much ([AlbumArtCache]'s
     * bounded read), a stored copy past it is refused ([DownloadedCoverStore]
     * refuses the save), and the exported provider serves at most this much
     * to a system client. A "picture" past it is junk or an attack, not art;
     * stated here, in the one module all three can see, so the bound is one
     * number instead of three that drift apart.
     */
    const val MAX_ART_BYTES: Long = 20L * 1024 * 1024

    /**
     * The suffix of the authority the app's `EmbeddedArtProvider` answers to.
     * The package name comes first and is the app's REAL one at runtime
     * (`com.stash.app` in a release build, `com.stash.app.debug` in a debug
     * build), so the manifest's `${applicationId}.embeddedart` and the address
     * built here are always the same string — and two builds installed side by
     * side never fight over one authority (a fixed authority made the debug
     * APK refuse to install next to the official app with
     * INSTALL_FAILED_CONFLICTING_PROVIDER).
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
     * A `content://` URI for the same embedded picture that the system's own
     * loaders can read: the app's `EmbeddedArtProvider` serves the bytes for
     * `content://…/art/<trackId>`. System media surfaces (the media
     * notification, Android Auto) cannot open an [isEmbedded] address — it
     * points INTO the row's own audio file by a convention only this app's
     * image loader understands — so the media-session builders swap such an
     * address for this URI before handing the item to Media3. The provider
     * answers by track id: nothing but a downloaded row's own embedded picture
     * is reachable through it.
     */
    fun systemArtUriFor(trackId: Long): String = "content://$systemArtAuthority/$PATH_ART/$trackId"

    /**
     * The cover address a SYSTEM surface (the media notification, the system
     * card, Android Auto) draws for a row, or null when the row records none.
     * An [isEmbedded] address — a picture inside the row's own audio file that
     * only the app's image loader can open — is swapped for [systemArtUriFor]'s
     * `content://` address, which the app's read-only `EmbeddedArtProvider`
     * serves. Any other non-blank address (a durable copy's path, a remote
     * URL) is handed through as it is, and the downloaded-art backfill's blank
     * `""` checked-and-none sentinel is no address at all.
     */
    fun systemArtPathFor(trackId: Long, albumArtPath: String?): String? = when {
        isEmbedded(albumArtPath) -> systemArtUriFor(trackId)
        albumArtPath.isNullOrBlank() -> null
        else -> albumArtPath
    }

    private const val PATH_ART = "art"
}
