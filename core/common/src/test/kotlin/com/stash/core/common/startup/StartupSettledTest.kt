package com.stash.core.common.startup

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

class StartupSettledTest {

    // One test: the mark is for the life of the process (this JVM), as in the app.
    @Test
    fun `work waits until the start is marked settled, and nothing waits after`() = runTest {
        val waiting = async { StartupSettled.await() }
        runCurrent()
        assertThat(StartupSettled.isSettled).isFalse()
        assertThat(waiting.isCompleted).isFalse()

        StartupSettled.markSettled()
        runCurrent()
        assertThat(waiting.isCompleted).isTrue()

        // A second mark changes nothing, and a later wait returns at once.
        StartupSettled.markSettled()
        StartupSettled.await()
        assertThat(StartupSettled.isSettled).isTrue()
    }
}
