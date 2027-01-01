package com.stash.feature.library

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** With the block ticked, the questions promised that liked songs stay while the block took them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaylistDeleteCopyTest {

    private fun words(id: Int, vararg args: Any): String = RuntimeEnvironment.getApplication().getString(id, *args)

    @Test fun `deleting a playlist says which songs stay, and that a block leaves them alone`() {
        assertEquals(
            "“Road trip” is removed, and its songs are deleted from your device, except songs that are also in Liked Songs " +
                "or another playlist. Your own files stay on your phone. This cannot be undone.",
            words(deletePlaylistBody(alsoBlock = false), "Road trip"),
        )
        assertEquals(
            "“Road trip” is removed, and its songs are deleted from your device, except songs that are also in Liked Songs " +
                "or another playlist. Those stay and aren't blocked. Your own files stay on your phone. This cannot be undone.",
            words(deletePlaylistBody(alsoBlock = true), "Road trip"),
        )
    }

    @Test fun `songs picked to be blocked go from everywhere, and the question says so`() {
        assertEquals(
            "Removes the song from every playlist and Liked Songs, and deletes its download.",
            words(removeSongBody(alsoBlock = true)),
        )
        assertEquals(
            "Removes the songs from every playlist and Liked Songs, and deletes their downloads.",
            words(removeSongsBody(alsoBlock = true)),
        )
        assertEquals(
            "Removes the song from this playlist. If it's also in Liked Songs or an in-app playlist, the file stays so those " +
                "lists keep playing.",
            words(removeSongBody(alsoBlock = false)),
        )
    }
}
