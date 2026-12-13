package com.stash.core.data.db.dao

/** A song's title and its YouTube video: one of the listener's own songs a radio can start from. */
data class TitledVideo(
    val title: String,
    val videoId: String,
)
