package com.stash.core.data.db.dao

import androidx.room.ColumnInfo

/**
 * What a Stash Mix reads of each of the listener's songs while it chooses: the five columns
 * [com.stash.core.data.mix.MixGenerator] filters and scores on, and nothing else.
 *
 * A mix weighs the whole library to pick a few dozen songs. Reading every song as a whole
 * [com.stash.core.data.db.entity.TrackEntity] for that cost about 150 MB of heap on a 66,700-song library
 * (measured 2026-12-14), and several refreshes at once ran the app out of memory. Only the songs a mix
 * picked are read whole ([TrackDao.getByIds]).
 */
data class MixPoolTrack(
    val id: Long,
    val title: String,
    val artist: String,
    @ColumnInfo(name = "lastfm_user_playcount") val lastfmUserPlaycount: Int? = null,
    @ColumnInfo(name = "lastfm_user_loved") val lastfmUserLoved: Boolean = false,
)
