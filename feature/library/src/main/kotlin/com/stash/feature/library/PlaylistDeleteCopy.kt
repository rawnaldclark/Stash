package com.stash.feature.library

/**
 * What the question before a playlist and its songs are deleted says, with [alsoBlock] as its tick stands. A block hides a
 * song everywhere, so the songs that stay in Liked Songs or another playlist aren't blocked, and the question says so
 * (MusicRepository.deletePlaylistWithCascade).
 */
internal fun deletePlaylistBody(name: String, alsoBlock: Boolean): String =
    "\"$name\" is removed, and its songs are deleted from your device, except songs that are also in Liked Songs or another " +
        "playlist. " + (if (alsoBlock) "Those stay and aren't blocked. " else "") + "This cannot be undone."

/**
 * What the question before one song is taken out of a playlist says, with [alsoBlock] as its tick stands: a song picked to
 * be blocked goes from everywhere (MusicRepository.removeTrackFromPlaylistAndMaybeDelete).
 */
internal fun removeSongBody(alsoBlock: Boolean): String =
    if (alsoBlock) {
        "Removes the song from every playlist and Liked Songs, and deletes its download."
    } else {
        "Removes the song from this playlist. If it's also in Liked Songs or an in-app playlist, the file stays so those lists keep playing."
    }

/** [removeSongBody] for several songs. */
internal fun removeSongsBody(alsoBlock: Boolean): String =
    if (alsoBlock) {
        "Removes the songs from every playlist and Liked Songs, and deletes their downloads."
    } else {
        "Removes the songs from this playlist. If any are also in Liked Songs or an in-app playlist, the file stays so those lists keep playing."
    }
