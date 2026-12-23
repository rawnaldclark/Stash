package com.stash.core.data.di

import android.content.Context
import androidx.room.Room
import com.stash.core.data.db.LibraryGate
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.dao.ArtistProfileCacheDao
import com.stash.core.data.db.dao.DownloadQueueDao
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.RemoteSnapshotDao
import com.stash.core.data.db.dao.SourceAccountDao
import com.stash.core.data.db.dao.SyncHistoryDao
import com.stash.core.data.db.dao.TrackDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Hilt module providing the Room [StashDatabase] singleton and all DAO
 * instances derived from it.
 */
@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context, gate: LibraryGate): StashDatabase {
        return Room.databaseBuilder(
            context,
            StashDatabase::class.java,
            StashDatabase.DATABASE_NAME,
        )
            // Single source of truth for the chain — DatabaseBackupManager's
            // merge-import opens a second Room instance over a staged backup
            // file with this same array, so an older backup can be rolled
            // forward to the live schema before rows are copied out of it.
            .addMigrations(*StashDatabase.ALL_MIGRATIONS)
            // Android's own helper, as without this, until a restore closes the library for good.
            .openHelperFactory(gate)
            // No fallbackToDestructiveMigration() — if a migration is missing,
            // the app will crash on startup instead of silently wiping the
            // user's entire library. This forces us to write proper migrations
            // for every schema change. The crash is preferable to data loss.
            .build()
    }

    @Provides
    fun provideTrackDao(db: StashDatabase): TrackDao = db.trackDao()

    @Provides
    fun provideCloudDao(db: StashDatabase): com.stash.core.data.db.dao.CloudDao = db.cloudDao()

    @Provides
    fun provideSpotifyAccountDao(db: StashDatabase): com.stash.core.data.db.dao.SpotifyAccountDao = db.spotifyAccountDao()

    @Provides
    fun providePlaylistDao(db: StashDatabase): PlaylistDao = db.playlistDao()

    @Provides
    fun providePlaylistOrderDao(db: StashDatabase): com.stash.core.data.db.dao.PlaylistOrderDao = db.playlistOrderDao()

    @Provides
    fun provideSyncHistoryDao(db: StashDatabase): SyncHistoryDao = db.syncHistoryDao()

    @Provides
    fun provideDownloadQueueDao(db: StashDatabase): DownloadQueueDao = db.downloadQueueDao()

    @Provides
    fun provideSourceAccountDao(db: StashDatabase): SourceAccountDao = db.sourceAccountDao()

    @Provides
    fun provideRemoteSnapshotDao(db: StashDatabase): RemoteSnapshotDao = db.remoteSnapshotDao()

    @Provides
    fun provideArtistProfileCacheDao(db: StashDatabase): ArtistProfileCacheDao =
        db.artistProfileCacheDao()

    @Provides
    fun provideArtistImageDao(db: StashDatabase): com.stash.core.data.db.dao.ArtistImageDao =
        db.artistImageDao()

    @Provides
    fun provideArtistGenreDao(db: StashDatabase): com.stash.core.data.db.dao.ArtistGenreDao =
        db.artistGenreDao()

    @Provides
    fun provideAlbumBackCoverDao(db: StashDatabase): com.stash.core.data.db.dao.AlbumBackCoverDao =
        db.albumBackCoverDao()

    @Provides
    fun provideListeningEventDao(db: StashDatabase): com.stash.core.data.db.dao.ListeningEventDao =
        db.listeningEventDao()

    @Provides
    fun provideTrackTagDao(db: StashDatabase): com.stash.core.data.db.dao.TrackTagDao =
        db.trackTagDao()

    @Provides
    fun provideStashMixRecipeDao(db: StashDatabase): com.stash.core.data.db.dao.StashMixRecipeDao =
        db.stashMixRecipeDao()

    @Provides
    fun provideDiscoveryQueueDao(db: StashDatabase): com.stash.core.data.db.dao.DiscoveryQueueDao =
        db.discoveryQueueDao()

    @Provides
    fun provideTrackBlocklistDao(db: StashDatabase): com.stash.core.data.db.dao.TrackBlocklistDao =
        db.trackBlocklistDao()

    @Provides
    fun provideListeningSummaryDao(db: StashDatabase): com.stash.core.data.db.dao.ListeningSummaryDao =
        db.listeningSummaryDao()

    @Provides
    fun provideTrackSkipEventDao(db: StashDatabase): com.stash.core.data.db.dao.TrackSkipEventDao =
        db.trackSkipEventDao()

    @Provides
    fun provideArtistFamilyDao(db: StashDatabase): com.stash.core.data.db.dao.ArtistFamilyDao =
        db.artistFamilyDao()

    @Provides
    fun provideRecsHistoryDao(db: StashDatabase): com.stash.core.data.db.dao.RecsHistoryDao =
        db.recsHistoryDao()

    @Provides
    fun provideLyricsDao(db: StashDatabase): com.stash.core.data.db.dao.LyricsDao =
        db.lyricsDao()

    @Provides
    fun provideLastFmCacheDao(db: StashDatabase): com.stash.core.data.db.dao.LastFmCacheDao =
        db.lastFmCacheDao()

    @Provides
    fun provideSpotifyResolutionDao(db: StashDatabase): com.stash.core.data.db.dao.SpotifyResolutionDao =
        db.spotifyResolutionDao()

    @Provides
    fun provideAddonRefDao(db: StashDatabase): com.stash.core.data.db.dao.AddonRefDao =
        db.addonRefDao()

    @Provides
    fun provideFlacUpgradeQueueDao(db: StashDatabase): com.stash.core.data.db.dao.FlacUpgradeQueueDao =
        db.flacUpgradeQueueDao()

    @Provides
    fun provideListenSubmissionDao(db: StashDatabase): com.stash.core.data.db.dao.ListenSubmissionDao =
        db.listenSubmissionDao()

    @Provides
    fun provideSyncUndoDao(db: StashDatabase): com.stash.core.data.db.dao.SyncUndoDao =
        db.syncUndoDao()

    @Provides
    fun provideSharedMixDao(db: StashDatabase): com.stash.core.data.db.dao.SharedMixDao = db.sharedMixDao()

    @Provides
    fun provideScannedSongDao(db: StashDatabase): com.stash.core.data.db.dao.ScannedSongDao =
        db.scannedSongDao()

    @Provides
    fun provideListeningHistoryDao(db: StashDatabase): com.stash.core.data.db.dao.ListeningHistoryDao =
        db.listeningHistoryDao()

    /** This phone's own plays and skips, as the web export reads them; Your record (feature:record) reads them the same way. */
    @Provides
    fun provideWebLibraryExportDao(db: StashDatabase): com.stash.core.data.db.dao.WebLibraryExportDao =
        db.webLibraryExportDao()

    /** The library's covers by words, for Your record's own art (read only). */
    @Provides
    fun provideLibraryArtDao(db: StashDatabase): com.stash.core.data.db.dao.LibraryArtDao = db.libraryArtDao()

    /** Your record's imported plays (`record_plays`): a Spotify export, kept apart from this phone's own history. */
    @Provides
    fun provideRecordPlayDao(db: StashDatabase): com.stash.core.data.db.dao.RecordPlayDao = db.recordPlayDao()

    /** Your record's lengths pass: the songs it couldn't time (`record_lengths`). */
    @Provides
    fun provideRecordLengthDao(db: StashDatabase): com.stash.core.data.db.dao.RecordLengthDao = db.recordLengthDao()

    /** Your record's songs hidden on Spotify (`record_hidden`), from a Spotify export. */
    @Provides
    fun provideRecordHiddenDao(db: StashDatabase): com.stash.core.data.db.dao.RecordHiddenDao = db.recordHiddenDao()

    /** Your record's taste and the songs put back into mixes (`record_taste`, `record_taste_songs`, `record_taste_keep`). */
    @Provides
    fun provideRecordTasteDao(db: StashDatabase): com.stash.core.data.db.dao.RecordTasteDao = db.recordTasteDao()
}
