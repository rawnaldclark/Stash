package com.stash.feature.record.mixes

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.LibrarySwaps
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Which playlist a mix was saved to, by row id: kept from one start to the next, and never another playlist after a restore. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class RecordMixSavesTest {

    private val phone: Context = ApplicationProvider.getApplicationContext()
    private val file = phone.getSharedPreferences("your_record", Context.MODE_PRIVATE)

    /** The app started once more: a process has an application of its own, over the same files. */
    private class AppStart(phone: Context) : ContextWrapper(phone) {
        override fun getApplicationContext(): Context = this
    }

    @Test fun `after a restore every mix offers Save again, and Open never opens another playlist`() {
        val first = AppStart(phone)
        RecordMixSaves(first).remember("constants", "songs", 7L)
        assertThat(RecordMixSaves(AppStart(phone)).playlistOf("constants", "songs")).isEqualTo(7L)

        LibrarySwaps.note(first)
        RecordMixSaves(first).remember("week", "songs", 8L) // by the app that restored, until it starts again
        assertThat(RecordMixSaves(first).playlistOf("constants", "songs")).isEqualTo(7L)

        val saves = RecordMixSaves(AppStart(phone))
        assertThat(saves.playlistOf("constants", "songs")).isNull()
        assertThat(saves.playlistOf("week", "songs")).isNull()

        // The next save is kept as ever, and clears out the old entries. The record's other settings share the file
        file.edit().putBoolean("another_setting", true).commit()
        saves.remember("year:2026", "songs", 3L)
        assertThat(RecordMixSaves(AppStart(phone)).playlistOf("year:2026", "songs")).isEqualTo(3L)
        assertThat(file.all.keys).containsExactly("another_setting", "mix_saved-1:year:2026")
    }

    @Test fun `the update keeps what was saved, also on a phone that had restored before`() {
        phone.getSharedPreferences("library_swaps", Context.MODE_PRIVATE).edit().putLong("count", 1L).commit()
        file.edit().putString("mix_saved:constants", "songs:7").commit()
        assertThat(RecordMixSaves(AppStart(phone)).playlistOf("constants", "songs")).isEqualTo(7L)
    }
}
