package com.stash.core.media.tuning

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.LibrarySwaps
import java.io.File
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The app's own tuning notes, by row id: read again at the next start, and never for another song once a backup has replaced the library. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class SongReadingNotesTest {

    private val phone: Context = ApplicationProvider.getApplicationContext()

    /** The app started once more: a process has an application of its own, over the same files. */
    private class AppStart(phone: Context) : ContextWrapper(phone) {
        override fun getApplicationContext(): Context = this
    }

    @Test fun `a restored song isn't tuned by the reading of the one that had its number`() {
        val first = AppStart(phone)
        SongReadingNotes.of(first).put("7", -31.5f, 0.9f, settled = true)
        assertThat(SongReadingNotes.of(AppStart(phone)).get("7")!!.cents).isEqualTo(-31.5f)

        LibrarySwaps.note(first)
        SongReadingNotes.of(first).put("8", 12f, 0.9f, settled = true) // still playing, in the app that restored
        assertThat(SongReadingNotes.of(first).get("7")!!.cents).isEqualTo(-31.5f)

        val notes = SongReadingNotes.of(AppStart(phone))
        assertThat(notes.get("7")).isNull()
        assertThat(notes.get("8")).isNull()
        assertThat(File(phone.noBackupFilesDir, "tuning-readings.tsv").exists()).isFalse() // nothing reads it any more
        notes.put("7", 2f, 0.9f, settled = true)
        assertThat(SongReadingNotes.of(AppStart(phone)).get("7")!!.cents).isEqualTo(2f)
    }

    @Test fun `the update keeps the notes, also on a phone that had restored before`() {
        phone.getSharedPreferences("library_swaps", Context.MODE_PRIVATE).edit().putLong("count", 1L).commit()
        File(phone.noBackupFilesDir, "tuning-readings.tsv").writeText("7\t-31.5\t0.9\t1\t5\n")
        assertThat(SongReadingNotes.of(AppStart(phone)).get("7")!!.cents).isEqualTo(-31.5f)
    }
}
