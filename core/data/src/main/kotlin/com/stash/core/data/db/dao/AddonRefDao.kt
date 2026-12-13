package com.stash.core.data.db.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import com.stash.core.data.db.entity.AddonRefEntity

/** Storage for [AddonRefEntity]. Freshness (TTLs) is the caller's concern. */
@Dao
interface AddonRefDao {

    @Query("SELECT * FROM addon_refs WHERE addon_id = :addonId AND song_key = :songKey")
    suspend fun get(addonId: String, songKey: String): AddonRefEntity?

    @Upsert
    suspend fun upsert(entity: AddonRefEntity)

    /** Several rows in one transaction (an album page's songs). */
    @Upsert
    suspend fun upsertAll(entities: List<AddonRefEntity>)

    /** [songKeys]' rows of [addonId], for a batch that must not write what is already there (at most a few hundred keys). */
    @Query("SELECT * FROM addon_refs WHERE addon_id = :addonId AND song_key IN (:songKeys)")
    suspend fun getAll(addonId: String, songKeys: List<String>): List<AddonRefEntity>

    /** One song's row of [addonId]: a ref the add-on no longer knows (`not_found` from `/stream`). */
    @Query("DELETE FROM addon_refs WHERE addon_id = :addonId AND song_key = :songKey")
    suspend fun delete(addonId: String, songKey: String): Int

    /**
     * Every row of [addonId]: the add-on was removed, so a later add-on with the same id never
     * inherits its answers (add-ons plan phase 4 §2.4).
     */
    @Query("DELETE FROM addon_refs WHERE addon_id = :addonId")
    suspend fun deleteFor(addonId: String): Int

    /** Drops [addonId]'s rows whose newest stamp is older than [before]; keeps the table small. */
    @Query(
        "DELETE FROM addon_refs WHERE addon_id = :addonId AND resolved_at < :before " +
            "AND COALESCE(lossless_miss_at, 0) < :before AND COALESCE(aac_miss_at, 0) < :before",
    )
    suspend fun deleteOlderThan(addonId: String, before: Long): Int
}
