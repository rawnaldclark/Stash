package com.stash.feature.sync.components

import org.junit.Assert.assertEquals
import org.junit.Test

/** What a press on the TV's time does. */
class TvTimePickerTest {

    @Test fun `the hour reads as a 12-hour clock says it`() =
        assertEquals(listOf(12, 1, 11, 12, 1, 11), listOf(0, 1, 11, 12, 13, 23).map(::hourOnClock))

    @Test fun `minutes go to the next or the last five, round the hour`() {
        assertEquals(listOf(5, 10, 35, 0), listOf(0, 7, 30, 58).map { stepMinute(it, 1) })
        assertEquals(listOf(55, 5, 25, 55), listOf(0, 7, 30, 58).map { stepMinute(it, -1) })
    }
}
