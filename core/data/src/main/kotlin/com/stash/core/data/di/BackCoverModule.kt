package com.stash.core.data.di

import com.stash.core.data.backcover.AlbumBackCoverRepository
import com.stash.core.data.backcover.AlbumBackCovers
import com.stash.core.data.backcover.CoverArtArchiveClient
import com.stash.core.data.backcover.CoverArtArchiveClientImpl
import com.stash.core.data.backcover.DiscogsClient
import com.stash.core.data.backcover.DiscogsClientImpl
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class BackCoverModule {
    @Binds abstract fun bindCoverArtArchiveClient(impl: CoverArtArchiveClientImpl): CoverArtArchiveClient
    @Binds abstract fun bindDiscogsClient(impl: DiscogsClientImpl): DiscogsClient
    @Binds abstract fun bindAlbumBackCovers(impl: AlbumBackCoverRepository): AlbumBackCovers
    @Binds abstract fun bindSongAlbums(impl: com.stash.core.data.backcover.CatalogSongAlbums): com.stash.core.data.backcover.SongAlbums
    @Binds abstract fun bindBackCoverSources(impl: com.stash.core.data.backcover.PreferenceBackCoverSources): com.stash.core.data.backcover.BackCoverSources
}
