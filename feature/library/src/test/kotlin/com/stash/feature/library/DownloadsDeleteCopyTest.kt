package com.stash.feature.library

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Your Downloads says which songs went and which stayed, as every playlist does. */
class DownloadsDeleteCopyTest {

    @Test fun `the question names the songs that keep their file`() {
        for (body in listOf(DELETE_DOWNLOAD_BODY, DELETE_DOWNLOADS_BODY)) {
            assertThat(body).contains("also in Liked Songs or another playlist")
            assertThat(body).contains("Your Downloads")
        }
    }

    @Test fun `afterwards it says what happened to each song`() {
        assertThat(downloadsDeletedMessage(deleted = 1, kept = 0)).isEqualTo("Deleted from your library.")
        assertThat(downloadsDeletedMessage(deleted = 3, kept = 0)).isEqualTo("Deleted 3 songs from your library.")
        assertThat(downloadsDeletedMessage(deleted = 0, kept = 1))
            .isEqualTo("Removed from Your Downloads. It stays on your phone, for Liked Songs or another playlist.")
        assertThat(downloadsDeletedMessage(deleted = 0, kept = 2))
            .isEqualTo("Removed 2 songs from Your Downloads. They stay on your phone, for Liked Songs or another playlist.")
        assertThat(downloadsDeletedMessage(deleted = 1, kept = 1))
            .isEqualTo("Deleted 1 song from your library. 1 stays on your phone, for Liked Songs or another playlist.")
        assertThat(downloadsDeletedMessage(deleted = 3, kept = 2))
            .isEqualTo("Deleted 3 songs from your library. 2 stay on your phone, for Liked Songs or another playlist.")
    }
}
