package com.stash.feature.library

import androidx.annotation.StringRes

/**
 * What the question before a playlist and its songs are deleted says (its name goes in), with [alsoBlock] as its tick
 * stands. A block hides a song everywhere, so the songs that stay in Liked Songs or another playlist aren't blocked, and the
 * question says so (MusicRepository.deletePlaylistWithCascade).
 */
@StringRes
internal fun deletePlaylistBody(alsoBlock: Boolean): Int =
    if (alsoBlock) R.string.library_delete_playlist_body_block else R.string.library_delete_playlist_body

/**
 * What the question before one song is taken out of a playlist says, with [alsoBlock] as its tick stands: a song picked to
 * be blocked goes from everywhere (MusicRepository.removeTrackFromPlaylistAndMaybeDelete).
 */
@StringRes
internal fun removeSongBody(alsoBlock: Boolean): Int =
    if (alsoBlock) R.string.playlist_remove_song_dialog_body_block else R.string.playlist_remove_song_dialog_body

/** [removeSongBody] for several songs. */
@StringRes
internal fun removeSongsBody(alsoBlock: Boolean): Int =
    if (alsoBlock) R.string.playlist_remove_playlist_dialog_body_block else R.string.playlist_remove_playlist_dialog_body
