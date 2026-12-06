package com.stash.data.download.di

import com.stash.core.data.prefs.QualityPreference
import com.stash.core.data.sync.TrackDownloader
import com.stash.data.download.TrackUploaderImpl
import com.stash.data.download.prefs.QualityPreferencesManager
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Hilt module for the download layer.
 *
 * Binds abstraction interfaces defined in `:core:data` to their concrete
 * implementations in `:data:download`, preventing circular module dependencies
 * while allowing feature modules and sync workers to use the download pipeline.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class DownloadModule {

    /**
     * Provides [TrackUploaderImpl] wherever [TrackUploader] is injected.
     */
    @Binds
    @Singleton
    abstract fun bindTrackUploader(impl: TrackUploaderImpl): TrackUploader

    /**
     * Provides [QualityPreferencesManager] wherever [QualityPreference] is injected.
     */
    @Binds
    @Singleton
    abstract fun bindQualityPreference(impl: QualityPreferencesManager): QualityPreference

    /** Save to Google Drive names songs the way the uploader does ([DriveUploadNaming]). */
    @Binds
    @Singleton
    abstract fun bindUploadNaming(impl: com.stash.data.download.cloud.DriveUploadNaming): com.stash.data.cloud.upload.UploadNaming

    /** A saved file's missing album, year, track number and genre come from a public catalogue. */
    @Binds
    abstract fun bindExtraTagSource(impl: com.stash.data.download.files.CatalogueTags): com.stash.data.download.files.ExtraTagSource

    /** The one-time check for clips reads each FLAC's end through the file's own path or document. */
    @Binds
    abstract fun bindFlacLengthsReader(impl: com.stash.data.download.clips.FlacTailReader): com.stash.data.download.clips.FlacLengthsReader

    /**
     * Library Health's cover-cleanup state outlives the process (the run is
     * a WorkManager job): the on-disk store its worker writes and the
     * screens read.
     */
    @Binds
    @Singleton
    abstract fun bindCoverCleanupStateStore(impl: com.stash.data.download.files.DataStoreCoverCleanupStateStore): com.stash.data.download.files.CoverCleanupStateStore

    /**
     * The downloaded-art backfill's state outlives the process the same
     * way (the sweep is a WorkManager job): the on-disk store its worker
     * writes and Library Health's "Missing album covers" row reads.
     */
    @Binds
    @Singleton
    abstract fun bindDownloadedArtBackfillStateStore(impl: com.stash.data.download.backfill.DataStoreDownloadedArtBackfillStateStore): com.stash.data.download.backfill.DownloadedArtBackfillStateStore
}
