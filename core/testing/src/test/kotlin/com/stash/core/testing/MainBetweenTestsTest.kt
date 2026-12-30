package com.stash.core.testing

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One test's leftovers don't fail the next one. */
@OptIn(ExperimentalCoroutinesApi::class)
class MainBetweenTestsTest {

    @Test fun `work that comes back to the main thread after its test is dropped, and fails no other test`() {
        val end = CountDownLatch(1)
        val ended = CountDownLatch(1)
        var cameBack = false
        Dispatchers.setMain(StandardTestDispatcher())
        runTest {
            // A view model nobody closes.
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                withContext(Dispatchers.IO) {
                    end.await(10, TimeUnit.SECONDS)
                    ended.countDown()
                }
                cameBack = true
            }
            testScheduler.runCurrent()
        }
        Dispatchers.resetMain()
        end.countDown()
        assertThat(ended.await(10, TimeUnit.SECONDS)).isTrue()
        // A moment for it to reach for the main thread.
        Thread.sleep(200)

        // This is what threw UncaughtExceptionsBeforeTest.
        runTest { assertThat(cameBack).isFalse() }
    }

    @Test fun `a test that uses the main thread without setting one is told so`() {
        val told = runCatching { Dispatchers.Main.immediate }.exceptionOrNull()
        assertThat(told).isInstanceOf(IllegalStateException::class.java)
        assertThat(told).hasMessageThat().contains("setMain")
    }
}
