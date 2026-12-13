package com.stash.feature.settings.components

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * The sign-in pages' loading bar ([settledLoading]): on at once when a page starts, off only once loading has
 * stayed finished for the settle time, so a redirect chain (Google's sign-in) shows one bar, not a blink per page.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SignInLoadingBarTest {

    private val settle = SIGN_IN_LOADING_SETTLE_MS

    /** What the bar showed, in order, as (virtual time, shown). */
    private fun TestScope.watch(loading: MutableStateFlow<Boolean>): List<Pair<Long, Boolean>> {
        val shown = mutableListOf<Pair<Long, Boolean>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            loading.settledLoading(settle).collect { shown += testScheduler.currentTime to it }
        }
        return shown
    }

    @Test
    fun `a page that starts shows the bar at once`() = runTest {
        val loading = MutableStateFlow(false)
        val shown = watch(loading)
        advanceTimeBy(settle + 1)
        loading.value = true
        runCurrent()
        assertThat(shown.last()).isEqualTo(testScheduler.currentTime to true)
    }

    @Test
    fun `the bar stays on through a redirect chain`() = runTest {
        val loading = MutableStateFlow(true)
        val shown = watch(loading)
        runCurrent()
        // Google's chain: finish, the next page starts 120 ms later, four times over.
        repeat(4) {
            advanceTimeBy(300)
            loading.value = false
            advanceTimeBy(120)
            loading.value = true
            runCurrent()
        }
        assertThat(shown).containsExactly(0L to true)
    }

    @Test
    fun `the bar goes once loading has stayed finished for the settle time`() = runTest {
        val loading = MutableStateFlow(true)
        val shown = watch(loading)
        runCurrent()
        advanceTimeBy(1_000)
        loading.value = false
        val finishedAt = testScheduler.currentTime
        advanceTimeBy(settle - 1)
        runCurrent()
        assertThat(shown.last().second).isTrue()
        advanceTimeBy(2)
        runCurrent()
        assertThat(shown).containsExactly(0L to true, finishedAt + settle to false).inOrder()
    }

    @Test
    fun `a page that starts again after the bar went shows it again`() = runTest {
        val loading = MutableStateFlow(true)
        val shown = watch(loading)
        runCurrent()
        loading.value = false
        advanceTimeBy(settle + 1)
        loading.value = true
        runCurrent()
        assertThat(shown.map { it.second }).containsExactly(true, false, true).inOrder()
    }
}
