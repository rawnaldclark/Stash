package com.stash.core.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * An artist's family, as MusicBrainz knows it: its other names, its bands and their members' other projects
 * (recommendations v2). Radio and Daily Discover use it so that MF DOOM's Viktor Vaughn or Deftones' Team Sleep
 * count as the seed artist, not as a new artist.
 *
 * A cache, like `lastfm_response_cache`: every row can be fetched again, so losing one costs a MusicBrainz call
 * and nothing else.
 *
 * - [artistKey] is [com.stash.core.data.recs.ArtistKey.of] of the name that was looked up.
 * - [membersJson] is a JSON array of the family members' keys, the artist's own key included.
 * - [found] is false when MusicBrainz has no confident match: the name rules alone then decide, and the
 *   lookup is retried sooner than a found family is refreshed.
 */
@Entity(tableName = "artist_family")
data class ArtistFamilyEntity(
    @PrimaryKey @ColumnInfo(name = "artist_key") val artistKey: String,
    @ColumnInfo(name = "members_json") val membersJson: String,
    @ColumnInfo(name = "found") val found: Boolean,
    @ColumnInfo(name = "fetched_at") val fetchedAt: Long,
)
