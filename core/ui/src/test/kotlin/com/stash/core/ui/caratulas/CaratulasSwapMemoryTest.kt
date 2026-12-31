package com.stash.core.ui.caratulas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class CaratulasSwapMemoryTest {

    @Test fun `a cover returning before the latest one is a backward change`() {
        val memory = CaratulasSwapMemory()
        memory.record("a")
        memory.record("b")
        memory.record("c")
        assertEquals(CaratulasDirection.BACKWARD, memory.directionFor("a"))
        assertEquals(CaratulasDirection.BACKWARD, memory.directionFor("b"))
    }

    @Test fun `a cover the history never saw says nothing`() {
        val memory = CaratulasSwapMemory()
        memory.record("a")
        memory.record("b")
        assertNull(memory.directionFor("new"))
    }

    @Test fun `the latest cover again says nothing`() {
        val memory = CaratulasSwapMemory()
        memory.record("a")
        memory.record("b")
        assertNull(memory.directionFor("b"))
    }

    @Test fun `a single entry says nothing`() {
        val memory = CaratulasSwapMemory()
        memory.record("a")
        assertNull(memory.directionFor("a"))
    }

    @Test fun `the buffer never grows past its fixed capacity`() {
        val memory = CaratulasSwapMemory()
        repeat(64) { memory.record("cover-$it") }
        assertEquals(8, memory.capacityBound())
        // The last eight are what the memory still knows; the rest were evicted.
        assertNull(memory.directionFor("cover-0"))
        assertNull(memory.directionFor("cover-55"))
        assertEquals(CaratulasDirection.BACKWARD, memory.directionFor("cover-58"))
        assertNull(memory.directionFor("cover-63"))
    }

    @Test fun `a repeat of the latest cover is not a change`() {
        val memory = CaratulasSwapMemory()
        memory.record("a")
        memory.record("a")
        memory.record("a")
        assertEquals(1, memory.size())
    }

    @Test fun `the size accessor keeps the capacity honest in tests`() {
        val memory = CaratulasSwapMemory()
        memory.record("a")
        memory.record("b")
        assertEquals(2, memory.size())
        assertNotNull(memory.directionFor("a"))
    }
}
