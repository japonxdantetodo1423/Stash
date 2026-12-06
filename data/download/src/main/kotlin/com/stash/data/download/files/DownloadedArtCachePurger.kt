package com.stash.data.download.files

/**
 * Drops the image caches that can outlive the cover files they were built
 * from (#928). Coil's memory and disk caches hold covers keyed by address;
 * after the cleanup deletes a durable copy (or a storage-mode switch
 * re-derives rows to other addresses), those cached entries would keep
 * drawing pictures whose files are gone — the "deleted cover reappears
 * offline" symptom. The download module only knows this contract; the app
 * module implements it against the app-wide Coil `ImageLoader`
 * ([com.stash.app.CoilArtCachePurger]).
 */
interface DownloadedArtCachePurger {

    /**
     * Clears every cached cover (memory and disk). Cheap enough to run
     * once per cleanup pass or storage-mode switch; anything on screen
     * re-reads what its row now points at.
     */
    suspend fun purgeCovers()
}
