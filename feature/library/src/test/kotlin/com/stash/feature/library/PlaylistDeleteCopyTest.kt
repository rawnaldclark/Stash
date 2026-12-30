package com.stash.feature.library

import org.junit.Assert.assertEquals
import org.junit.Test

/** With the block ticked, the questions promised that liked songs stay while the block took them. */
class PlaylistDeleteCopyTest {

    @Test fun `deleting a playlist says which songs stay, and that a block leaves them alone`() {
        assertEquals(
            "\"Road trip\" is removed, and its songs are deleted from your device, except songs that are also in Liked Songs " +
                "or another playlist. This cannot be undone.",
            deletePlaylistBody("Road trip", alsoBlock = false),
        )
        assertEquals(
            "\"Road trip\" is removed, and its songs are deleted from your device, except songs that are also in Liked Songs " +
                "or another playlist. Those stay and aren't blocked. This cannot be undone.",
            deletePlaylistBody("Road trip", alsoBlock = true),
        )
    }

    @Test fun `songs picked to be blocked go from everywhere, and the question says so`() {
        assertEquals(
            "Removes the song from every playlist and Liked Songs, and deletes its download.",
            removeSongBody(alsoBlock = true),
        )
        assertEquals(
            "Removes the songs from every playlist and Liked Songs, and deletes their downloads.",
            removeSongsBody(alsoBlock = true),
        )
        assertEquals(
            "Removes the song from this playlist. If it's also in Liked Songs or an in-app playlist, the file stays so those " +
                "lists keep playing.",
            removeSongBody(alsoBlock = false),
        )
    }
}
