package com.stash.feature.library

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** Genres found in the background reach the list on open or at rest, never mid-scroll. */
@OptIn(ExperimentalCoroutinesApi::class)
class PacedSnapshotsTest {

    private val rest = 4_000L

    private class Rig(scope: kotlinx.coroutines.CoroutineScope, rest: Long) {
        val latest = MutableStateFlow(1)
        val opened = MutableStateFlow(0)
        val scrolling = MutableStateFlow(false)
        val seen = mutableListOf<Int>()
        init {
            scope.launch { pacedSnapshots(latest, opened, scrolling, rest).collect { seen += it } }
        }
    }

    @Test fun the_first_value_is_shown_at_once() = runTest {
        val rig = Rig(this, rest)
        advanceTimeBy(1)
        assertThat(rig.seen).containsExactly(1)
        coroutineContext.cancelChildren()
    }

    @Test fun a_newer_value_waits_for_the_list_to_rest() = runTest {
        val rig = Rig(this, rest)
        advanceTimeBy(1)

        rig.latest.value = 2
        advanceTimeBy(rest - 100)
        assertThat(rig.seen).containsExactly(1)

        advanceTimeBy(200)
        assertThat(rig.seen).containsExactly(1, 2).inOrder()
        coroutineContext.cancelChildren()
    }

    @Test fun scrolling_holds_it_back_and_the_rest_starts_over_when_it_stops() = runTest {
        val rig = Rig(this, rest)
        advanceTimeBy(1)
        rig.scrolling.value = true
        advanceTimeBy(1)

        rig.latest.value = 2
        advanceTimeBy(60_000)
        assertThat(rig.seen).containsExactly(1)

        rig.scrolling.value = false
        advanceTimeBy(rest - 100)
        assertThat(rig.seen).containsExactly(1)
        advanceTimeBy(200)
        assertThat(rig.seen).containsExactly(1, 2).inOrder()
        coroutineContext.cancelChildren()
    }

    @Test fun a_scroll_during_the_rest_restarts_it() = runTest {
        val rig = Rig(this, rest)
        advanceTimeBy(1)
        rig.latest.value = 2
        advanceTimeBy(rest - 500)

        rig.scrolling.value = true
        advanceTimeBy(1)
        rig.scrolling.value = false
        advanceTimeBy(rest - 100)
        assertThat(rig.seen).containsExactly(1)

        advanceTimeBy(200)
        assertThat(rig.seen).containsExactly(1, 2).inOrder()
        coroutineContext.cancelChildren()
    }

    @Test fun opening_the_list_takes_the_latest_even_while_scrolling_is_flagged() = runTest {
        val rig = Rig(this, rest)
        advanceTimeBy(1)
        rig.scrolling.value = true
        rig.latest.value = 2
        advanceTimeBy(10)

        rig.opened.value = 1
        advanceTimeBy(10)

        assertThat(rig.seen).containsExactly(1, 2).inOrder()
        coroutineContext.cancelChildren()
    }

    @Test fun several_values_in_a_row_show_only_the_last_one() = runTest {
        val rig = Rig(this, rest)
        advanceTimeBy(1)

        rig.latest.value = 2
        advanceTimeBy(1_000)
        rig.latest.value = 3
        advanceUntilIdleOrRest()

        assertThat(rig.seen).containsExactly(1, 3).inOrder()
        coroutineContext.cancelChildren()
    }

    @Test fun a_value_equal_to_the_one_shown_changes_nothing() = runTest {
        val rig = Rig(this, rest)
        advanceTimeBy(1)

        rig.latest.value = 2
        advanceTimeBy(1_000)
        rig.latest.value = 1 // back to what is on screen
        advanceTimeBy(60_000)

        assertThat(rig.seen).containsExactly(1)
        coroutineContext.cancelChildren()
    }

    private fun kotlinx.coroutines.test.TestScope.advanceUntilIdleOrRest() = advanceTimeBy(rest + 100)
}
