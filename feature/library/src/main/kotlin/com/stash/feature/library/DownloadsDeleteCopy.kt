package com.stash.feature.library

/**
 * What the question before a song is deleted on Your Downloads' own page says. The rule is every playlist's: a song that
 * is also in Liked Songs or another playlist only leaves this one, with its file (MusicRepository.removeTrackFromPlaylistAndMaybeDelete).
 */
internal const val DELETE_DOWNLOAD_BODY =
    "Deletes the song and its audio file from your library. If it's also in Liked Songs or another playlist, it only leaves Your Downloads and the file stays."

/** [DELETE_DOWNLOAD_BODY] for several songs. */
internal const val DELETE_DOWNLOADS_BODY =
    "Deletes the songs and their audio files from your library. Any that are also in Liked Songs or another playlist only leave Your Downloads, and their files stay."

/** What it says afterwards: of the songs taken out, [kept] stayed for Liked Songs or another playlist and [deleted] are gone. */
internal fun downloadsDeletedMessage(deleted: Int, kept: Int): String {
    val stayed = "on your phone, for Liked Songs or another playlist."
    return when {
        kept == 0 && deleted <= 1 -> "Deleted from your library."
        kept == 0 -> "Deleted $deleted songs from your library."
        deleted == 0 && kept == 1 -> "Removed from Your Downloads. It stays $stayed"
        deleted == 0 -> "Removed $kept songs from Your Downloads. They stay $stayed"
        else -> "Deleted $deleted ${if (deleted == 1) "song" else "songs"} from your library. $kept ${if (kept == 1) "stays" else "stay"} $stayed"
    }
}
