package com.stash.app

import android.content.Context
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import com.stash.core.common.DataSaverArtCap
import com.stash.core.data.prefs.DataSaverSnapshot
import com.stash.core.ui.util.ArtSizeInterceptor
import com.stash.data.download.files.EmbeddedPictureReader
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath

/**
 * App-wide [ImageLoader] configuration.
 *
 * Tuned for the Search + Artist Profile surfaces, which render lots of
 * thumbnails concurrently:
 *  - 25% of heap for the in-memory bitmap cache.
 *  - 250 MB on-disk cache for artwork persistence between launches.
 *  - Shares the app's [OkHttpClient] so DNS/TLS reuse is maximal.
 *  - Crossfade off globally — the hero composables do their own crossfade.
 *  - [ArtSizeInterceptor]: a cover drawn bigger than its stored URL (Now
 *    Playing, above all) asks its host for a big enough variant, and draws the
 *    stored URL when that fails or turns out smaller; rows are untouched. No
 *    variant above 1200px on a metered network while Android's Data Saver
 *    restricts the app or Stash's own Data saver switch is on.
 *  - [EmbeddedArtFetcher]: the `embedded:<audio path>` cover addresses the
 *    "read from audio files" storage modes record (#928), drawn from the
 *    picture inside each downloaded file — with [EmbeddedArtFallbackResolver]
 *    as its fallback rung: an address whose file cannot be read any more
 *    (moved, grant revoked) falls back to the row's own remote cover, so
 *    the row does not go blank for it.
 *
 * The resolver is pulled from the Hilt graph through [EmbeddedArtEntryPoint]
 * rather than a parameter: the one caller ([StashApplication]'s
 * `SingletonImageLoader.setSafe`) has the graph built but no reason to know
 * the fetcher's rungs, and this way the fallback follows the resolver
 * wherever the loader is built. A graph that cannot be read (a build without
 * it, a test) builds the loader without the fallback rung — exactly the
 * behaviour before it existed.
 */
object CoilConfiguration {
    /** The Hilt graph's way in for [EmbeddedArtFallbackResolver]. */
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface EmbeddedArtEntryPoint {
        fun embeddedArtFallbackResolver(): EmbeddedArtFallbackResolver
    }

    fun build(
        context: PlatformContext,
        okHttp: OkHttpClient,
        embeddedArtReader: EmbeddedPictureReader,
    ): ImageLoader {
        // The application context the loader is built from is the one
        // EntryPointAccessors wants; runCatching keeps a graph that cannot
        // be read (or a context that is not the app's) from taking the
        // whole loader down — the fetcher simply runs without the rung.
        val embeddedArtFallback = runCatching {
            EntryPointAccessors.fromApplication(
                context as Context,
                EmbeddedArtEntryPoint::class.java,
            ).embeddedArtFallbackResolver()
        }.getOrNull()
        return ImageLoader.Builder(context)
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, 0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("coil").toOkioPath())
                    .maxSizeBytes(250L * 1024 * 1024)
                    .build()
            }
            .components {
                add(EmbeddedArtFetcher.Factory(embeddedArtReader, embeddedArtFallback))
                add(
                    ArtSizeInterceptor(
                        maxVariantPx = DataSaverArtCap(context) { DataSaverSnapshot.isOn(context) },
                    ),
                )
                add(OkHttpNetworkFetcherFactory(callFactory = { okHttp }))
            }
            .crossfade(false) // hero does its own crossfade
            .build()
    }
}
