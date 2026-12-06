package com.stash.app

import android.content.Context
import coil3.SingletonImageLoader
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import com.stash.data.download.files.DownloadedArtCachePurger

/**
 * The app-module half of [DownloadedArtCachePurger]: Coil's app-wide
 * `ImageLoader` ([CoilConfiguration], installed by [StashApplication]) is
 * the only thing that knows where the cover caches live, and it lives
 * here. Memory first (decoded bitmaps keyed by address), then the disk
 * cache — a cleared cache can only be rebuilt from addresses that still
 * resolve, which is exactly what the cleanup or the mode switch left
 * behind.
 */
@Singleton
class CoilArtCachePurger @Inject constructor(
    @ApplicationContext private val context: Context,
) : DownloadedArtCachePurger {

    override suspend fun purgeCovers() {
        val loader = SingletonImageLoader.get(context)
        loader.memoryCache?.clear()
        loader.diskCache?.clear()
    }
}
