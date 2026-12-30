package com.stash.feature.library

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Your Downloads says which songs went and which stayed, as every playlist does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DownloadsDeleteCopyTest {

    private val resources by lazy { RuntimeEnvironment.getApplication().resources }

    @Test fun `the question names the songs that keep their file`() {
        for (id in listOf(R.string.playlist_delete_library_song_dialog_body, R.string.playlist_delete_library_dialog_body)) {
            val body = resources.getString(id)
            assertThat(body).contains("also in Liked Songs or another playlist")
            assertThat(body).contains("Your Downloads")
        }
    }

    @Test fun `afterwards it says what happened to each song`() {
        assertThat(downloadsDeletedMessage(deleted = 1, kept = 0, resources)).isEqualTo("Deleted from your library.")
        assertThat(downloadsDeletedMessage(deleted = 3, kept = 0, resources)).isEqualTo("Deleted 3 songs from your library.")
        assertThat(downloadsDeletedMessage(deleted = 0, kept = 1, resources))
            .isEqualTo("Removed from Your Downloads. It stays on your phone, for Liked Songs or another playlist.")
        assertThat(downloadsDeletedMessage(deleted = 0, kept = 2, resources))
            .isEqualTo("Removed 2 songs from Your Downloads. They stay on your phone, for Liked Songs or another playlist.")
        assertThat(downloadsDeletedMessage(deleted = 1, kept = 1, resources))
            .isEqualTo("Deleted 1 song from your library. 1 stays on your phone, for Liked Songs or another playlist.")
        assertThat(downloadsDeletedMessage(deleted = 3, kept = 2, resources))
            .isEqualTo("Deleted 3 songs from your library. 2 stay on your phone, for Liked Songs or another playlist.")
    }
}
