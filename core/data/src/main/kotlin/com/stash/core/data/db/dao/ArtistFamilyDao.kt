package com.stash.core.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.stash.core.data.db.entity.ArtistFamilyEntity

/** The [ArtistFamilyEntity] cache. Staleness is the caller's concern, as with [LastFmCacheDao]. */
@Dao
interface ArtistFamilyDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ArtistFamilyEntity)

    @Query("SELECT * FROM artist_family WHERE artist_key = :key")
    suspend fun get(key: String): ArtistFamilyEntity?

    @Query("DELETE FROM artist_family WHERE fetched_at < :olderThanMs")
    suspend fun prune(olderThanMs: Long)
}
