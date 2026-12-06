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
