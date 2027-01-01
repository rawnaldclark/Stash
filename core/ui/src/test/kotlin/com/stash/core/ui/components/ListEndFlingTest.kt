package com.stash.core.ui.components

import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Quick swipes up at the end of Up next closed the sheet (Pixel 5, Dec 30): it never gets that speed now. */
class ListEndFlingTest {

    @Test fun `an upward fling the list has no room for ends there`() = runTest {
        assertEquals(Velocity(0f, -17_000f), ListEndFling.onPostFling(Velocity(0f, -400f), Velocity(120f, -17_000f)))
    }

    @Test fun `a downward one goes on to the sheet, which closes by it`() = runTest {
        assertEquals(Velocity.Zero, ListEndFling.onPostFling(Velocity.Zero, Velocity(0f, 3_000f)))
        assertEquals(Velocity.Zero, ListEndFling.onPostFling(Velocity.Zero, Velocity.Zero))
    }
}
