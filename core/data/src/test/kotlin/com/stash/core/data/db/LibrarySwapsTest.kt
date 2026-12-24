package com.stash.core.data.db

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The app started once more on [phone]: a process has an application of its own, over the same files. */
internal class AppStart(phone: Context) : ContextWrapper(phone) {
    override fun getApplicationContext(): Context = this
}

/** A phone that restored [times] before the version that names things by their library: 0.9.127 and 0.9.128 kept the count alone. */
internal fun restoredBeforeTheUpdate(phone: Context, times: Long) {
    check(phone.getSharedPreferences("library_swaps", Context.MODE_PRIVATE).edit().putLong("count", times).commit())
}

/** Which library the app is about, before, during and after a restore, and the names that go by it. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class LibrarySwapsTest {

    private val phone: Context = ApplicationProvider.getApplicationContext()

    @Test fun `the app that restores keeps to the old name, and each start after a restore has a new one`() {
        assertThat(LibrarySwaps.nameFor(AppStart(phone), "kept")).isEqualTo("kept")
        val first = AppStart(phone)
        LibrarySwaps.note(first)

        // It runs on until it starts again, also with what asks for its name only now
        assertThat(LibrarySwaps.count(first)).isEqualTo(1L)
        assertThat(LibrarySwaps.startedWith(first)).isEqualTo(0L)
        assertThat(LibrarySwaps.nameFor(first, "kept")).isEqualTo("kept")
        assertThat(LibrarySwaps.formerNames(first, "kept")).isEmpty()

        val second = AppStart(phone)
        assertThat(LibrarySwaps.startedWith(second)).isEqualTo(1L)
        assertThat(LibrarySwaps.nameFor(second, "kept")).isEqualTo("kept-1")
        assertThat(LibrarySwaps.formerNames(second, "kept")).containsExactly("kept")
        LibrarySwaps.note(second)
        assertThat(LibrarySwaps.nameFor(second, "kept")).isEqualTo("kept-1")
        assertThat(LibrarySwaps.formerNames(second, "kept")).containsExactly("kept")

        val third = AppStart(phone)
        assertThat(LibrarySwaps.nameFor(third, "kept")).isEqualTo("kept-2")
        assertThat(LibrarySwaps.formerNames(third, "kept")).containsExactly("kept", "kept-1").inOrder()
    }

    @Test fun `what an older version left keeps its name, also on a phone that had restored`() {
        restoredBeforeTheUpdate(phone, times = 2)
        val first = AppStart(phone)
        assertThat(LibrarySwaps.nameFor(first, "kept")).isEqualTo("kept")
        assertThat(LibrarySwaps.formerNames(first, "kept")).isEmpty()
        assertThat(LibrarySwaps.nameFor(AppStart(phone), "kept")).isEqualTo("kept")

        LibrarySwaps.note(first)
        assertThat(LibrarySwaps.nameFor(first, "kept")).isEqualTo("kept")
        val second = AppStart(phone)
        assertThat(LibrarySwaps.nameFor(second, "kept")).isEqualTo("kept-3")
        assertThat(LibrarySwaps.formerNames(second, "kept")).containsExactly("kept")
    }

    @Test fun `two restores in one run count from the library the app started with`() {
        val first = AppStart(phone)
        LibrarySwaps.note(first)
        LibrarySwaps.note(first) // the first one failed and was taken back, and the listener tried again
        assertThat(LibrarySwaps.nameFor(first, "kept")).isEqualTo("kept")

        val second = AppStart(phone)
        assertThat(LibrarySwaps.nameFor(second, "kept")).isEqualTo("kept-2")
        assertThat(LibrarySwaps.formerNames(second, "kept")).containsExactly("kept", "kept-1").inOrder()
    }
}
