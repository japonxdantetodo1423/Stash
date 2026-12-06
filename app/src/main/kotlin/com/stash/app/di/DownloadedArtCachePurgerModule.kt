package com.stash.app.di

import com.stash.app.CoilArtCachePurger
import com.stash.data.download.files.DownloadedArtCachePurger
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Binds the app's Coil cache purge ([CoilArtCachePurger]) for the download
 * module's cleanup pass and the settings' storage-mode switch (#928): both
 * change what rows point at, and Coil's caches would keep serving the
 * pictures those rows no longer have a file for.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class DownloadedArtCachePurgerModule {

    @Binds
    @Singleton
    abstract fun bindDownloadedArtCachePurger(impl: CoilArtCachePurger): DownloadedArtCachePurger
}
