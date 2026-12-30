package com.stash.feature.library

import android.content.res.Resources
import androidx.annotation.PluralsRes
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.feature.library.madeforyou.BotSession
import com.stash.feature.library.mixbuilder.FitMode
import com.stash.feature.library.mixbuilder.LibraryFit
import com.stash.feature.library.mixbuilder.MixBuilderUiState
import com.stash.feature.library.mixbuilder.fitWords
import com.stash.feature.library.mixbuilder.whenLabel
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Library's words moved from the code into strings.xml, and the English on screen stays what the code said. Only the ones
 * with a rule in them are here: a count, a joined piece, a mark that Android's resources drop unless it is escaped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibraryWordsTest {

    private val resources: Resources by lazy { RuntimeEnvironment.getApplication().resources }

    /** What the code said before, for [n]. */
    private fun counted(@PluralsRes plural: Int, vararg more: Any, before: (Int) -> String) {
        for (n in COUNTS) {
            assertWithMessage("$n").that(resources.getQuantityString(plural, n, n, *more)).isEqualTo(before(n))
        }
    }

    private fun songs(n: Int) = if (n == 1) "1 song" else "$n songs"
    private fun tracks(n: Int) = if (n == 1) "1 track" else "$n tracks"

    @Test fun `counts read as they did in the code`() {
        counted(R.plurals.library_songs_count) { songs(it) }
        counted(R.plurals.library_tracks_count) { tracks(it) }
        counted(R.plurals.library_queued_songs_for_download) { "Queued ${songs(it)} for download." }
        counted(R.plurals.library_removed_downloads_for_songs) { "Removed downloads for ${songs(it)}." }
        counted(R.plurals.library_deleted_songs_count) { "Deleted ${songs(it)}." }
        counted(R.plurals.library_removed_from_liked_songs) { "Removed ${songs(it)} from Liked Songs." }
        counted(R.plurals.library_liked_remove_dialog_title) { "Remove ${songs(it)} from Liked Songs?" }
        counted(R.plurals.library_upgrading_flac_count) { "Upgrading ${songs(it)} to FLAC — watch the notification." }
        counted(R.plurals.library_flac_dialog_summary, "1.2 GB") {
            "Upgrade ${tracks(it)} to FLAC? Roughly ~1.2 GB of downloads. Originals are replaced."
        }
        counted(R.plurals.library_flac_dialog_skipped) {
            "$it already-FLAC or not-downloaded ${if (it == 1) "track" else "tracks"} will be skipped."
        }
        counted(R.plurals.playlist_downloading_count) { "Downloading ${songs(it)}" }
        counted(R.plurals.playlist_deleted_from_library_count) { "Deleted ${songs(it)} from your library." }
        counted(R.plurals.playlist_deleted_from_device_count) { "Deleted ${songs(it)} from your device." }
        counted(R.plurals.playlist_removed_count) { "Removed ${songs(it)}." }
        counted(R.plurals.playlist_removed_blocked_count) { "Removed ${songs(it)}. Blocked from future syncs." }
        counted(R.plurals.playlist_removed_kept_elsewhere_count) { "Removed ${songs(it)}. Kept on disk (in other playlists)." }
        counted(R.plurals.playlist_removed_kept_protected_count) {
            "Removed ${songs(it)}. Kept on disk (also in Liked Songs or a custom playlist)."
        }
        counted(R.plurals.playlist_delete_library_dialog_title) { "Delete ${songs(it)} from library?" }
        counted(R.plurals.playlist_remove_playlist_dialog_title) { "Remove ${songs(it)} from this playlist?" }
        counted(R.plurals.allsongs_delete_dialog_title) { "Delete ${songs(it)}?" }
        counted(R.plurals.link_import_added_songs) { "Added ${songs(it)} to your library" }
        counted(R.plurals.playlist_export_saved) { "Saved ${songs(it)}." }
        counted(R.plurals.youtube_export_created) { "Added ${songs(it)} to a private playlist on YouTube Music." }
        counted(R.plurals.youtube_export_reason_refused) {
            "YouTube Music didn't take $it other ${if (it == 1) "song" else "songs"}."
        }
        counted(R.plurals.youtube_export_reason_failed) { "${songs(it)} couldn't be looked up or added just now." }
        counted(R.plurals.youtube_export_reason_past_limit) { "${songs(it)} didn't fit: a playlist there holds 5,000." }
        counted(R.plurals.mix_builder_fit_plain) { if (it == 1) "1 of your songs fits" else "${"%,d".format(it)} of your songs fit" }
        counted(R.plurals.madeforyou_thoughts_waiting) { "$it more ${if (it == 1) "thought" else "thoughts"} waiting" }
    }

    @Test fun `a batch delete says once what goes, and from where`() {
        counted(R.plurals.library_batch_delete_title) { "Delete ${songs(it)}?" }
        counted(R.plurals.library_batch_delete_body) { "${songs(it)} will be removed from your library." }
        counted(R.plurals.library_batch_delete_body_disk) { "${songs(it)} will be removed from your library and deleted from disk." }
    }

    @Test fun `Stash Bot sets the thousands of a song count apart`() {
        assertThat(BotSession.songs(1, resources)).isEqualTo("1 song")
        assertThat(BotSession.songs(25, resources)).isEqualTo("25 songs")
        assertThat(BotSession.songs(1_027, resources)).isEqualTo("1,027 songs")
    }

    @Test fun `New mix's button and years read as before`() {
        val words = { of: MixBuilderUiState -> fitWords(of, resources) }
        assertThat(words(MixBuilderUiState())).isEqualTo("Counting your songs")
        assertThat(words(MixBuilderUiState(fit = LibraryFit(1, emptyList())))).isEqualTo("1 of your songs fits")
        assertThat(words(MixBuilderUiState(fit = LibraryFit(1_121, emptyList())))).isEqualTo("1,121 of your songs fit")
        assertThat(words(MixBuilderUiState(fit = LibraryFit(94, emptyList(), FitMode.Both)))).isEqualTo("94 of your songs are both")
        assertThat(words(MixBuilderUiState(fit = LibraryFit(94, emptyList(), FitMode.Turns)))).isEqualTo("94 of yours fit, taking turns")
        assertThat(whenLabel(1990, 1999, resources)).isEqualTo("90s")
        assertThat(whenLabel(2000, 2009, resources)).isEqualTo("00s")
        assertThat(whenLabel(1970, 1999, resources)).isEqualTo("70s to 90s")
        assertThat(whenLabel(1994, 2003, resources)).isEqualTo("1994 to 2003")
        assertThat(whenLabel(1994, null, resources)).isEqualTo("1994")
    }

    @Test fun `the week's playlists are a word, as before`() {
        assertThat(resources.getStringArray(R.array.madeforyou_limit_numbers).toList())
            .containsExactly("one", "two", "three", "four", "five", "six").inOrder()
        assertThat(resources.getString(R.string.madeforyou_limit_title, "three")).isEqualTo("That's this week's three.")
        assertThat(resources.getString(R.string.madeforyou_limit_body, "Three", "January 5"))
            .startsWith("Three more on January 5. The ones you made are in your Library")
    }

    @Test fun `pieces that are joined on screen keep the space between them`() {
        assertThat(resources.getString(R.string.madeforyou_thin_listening) + resources.getString(R.string.madeforyou_thin_cloud_note))
            .isEqualTo(
                "Play and like a little more first: there isn't enough listening yet to make one from. " +
                    "Songs from your cloud storage don't count, because Stash Bot never sees them.",
            )
        // "Show me" follows on the same line.
        assertThat(resources.getString(R.string.madeforyou_saved_hint)).isEqualTo("On Home and in your Library. ")
    }

    @Test fun `the export's example keeps its quotation marks`() {
        assertThat(resources.getString(R.string.share_mix_export_desc))
            .isEqualTo("A text file with a song a line, \"Artist - Title\". Other apps and playlist converters can read it.")
    }

    private companion object {
        val COUNTS = listOf(0, 1, 2, 11, 1_027)
    }
}
