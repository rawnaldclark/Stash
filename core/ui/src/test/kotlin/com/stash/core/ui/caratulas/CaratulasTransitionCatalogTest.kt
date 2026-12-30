package com.stash.core.ui.caratulas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaratulasTransitionCatalogTest {

    @Test fun `catalog has twenty-four transitions with unique ids`() {
        // The twenty single transitions plus the four bidirectional pair blocks (punto 2).
        assertEquals(24, CaratulasTransition.entries.size)
        assertEquals(24, CaratulasTransition.entries.map { it.id }.toSet().size)
    }

    @Test fun `fundido is the default`() {
        assertEquals(CaratulasTransition.FUNDIDO, CaratulasTransition.DEFAULT)
        assertEquals(CaratulasTransition.FUNDIDO, CaratulasTransition.fromId(null))
        assertEquals(CaratulasTransition.FUNDIDO, CaratulasTransition.fromId("fundido"))
    }

    @Test fun `unknown ids fall back to fundido`() {
        assertEquals(CaratulasTransition.FUNDIDO, CaratulasTransition.fromId("no-existe"))
        assertEquals(CaratulasTransition.FUNDIDO, CaratulasTransition.fromId(""))
    }

    @Test fun `ids round trip`() {
        CaratulasTransition.entries.forEach { transition ->
            assertEquals(transition, CaratulasTransition.fromId(transition.id))
        }
        assertTrue(CaratulasTransition.entries.all { it.id == it.id.trim().lowercase() })
    }

    @Test fun `every family is populated`() {
        CaratulasFamily.entries.forEach { family ->
            assertTrue(CaratulasTransition.entries.any { it.family == family })
        }
    }

    @Test fun `the four pairs play the member the direction chose`() {
        assertEquals(CaratulasTransition.EMPUJE_ARRIBA, CaratulasTransition.EMPUJE_VERTICAL.member(forward = true))
        assertEquals(CaratulasTransition.EMPUJE_ABAJO, CaratulasTransition.EMPUJE_VERTICAL.member(forward = false))
        assertEquals(CaratulasTransition.EMPUJE_IZQUIERDA, CaratulasTransition.EMPUJE_HORIZONTAL.member(forward = true))
        assertEquals(CaratulasTransition.EMPUJE_DERECHA, CaratulasTransition.EMPUJE_HORIZONTAL.member(forward = false))
        assertEquals(CaratulasTransition.DIAPOSITIVA, CaratulasTransition.DIAPOSITIVA_PAREJA.member(forward = true))
        assertEquals(CaratulasTransition.DIAPOSITIVA_PARALAJE, CaratulasTransition.DIAPOSITIVA_PAREJA.member(forward = false))
        assertEquals(CaratulasTransition.FUNDIDO, CaratulasTransition.FUNDIDO_PAREJA.member(forward = true))
        assertEquals(CaratulasTransition.FUNDIDO_ZOOM, CaratulasTransition.FUNDIDO_PAREJA.member(forward = false))
    }

    @Test fun `a plain transition is its own member`() {
        CaratulasTransition.entries.filter { !it.isPairBlock }.forEach { transition ->
            assertEquals(transition, transition.member(forward = true))
            assertEquals(transition, transition.member(forward = false))
        }
    }

    @Test fun `the pair members fold into their blocks in the picker`() {
        val blocks = CaratulasTransition.entries.filter { it.isPairBlock }
        assertEquals(4, blocks.size)
        val members = CaratulasTransition.entries.filter { !it.inPicker }
        assertEquals(8, members.size)
        blocks.forEach { block ->
            assertTrue(block.inPicker)
            val pair = block.pair!!
            assertFalse(pair.first.inPicker)
            assertFalse(pair.second.inPicker)
            assertEquals(block, CaratulasTransition.pairOwnerOf(pair.first))
            assertEquals(block, CaratulasTransition.pairOwnerOf(pair.second))
        }
    }

    @Test fun `an old stored member id points at its block in the sheet`() {
        assertEquals(CaratulasTransition.EMPUJE_VERTICAL, CaratulasTransition.pairOwnerOf(CaratulasTransition.EMPUJE_ARRIBA))
        assertEquals(CaratulasTransition.FUNDIDO_PAREJA, CaratulasTransition.pairOwnerOf(CaratulasTransition.FUNDIDO_ZOOM))
        assertEquals(null, CaratulasTransition.pairOwnerOf(CaratulasTransition.CUBO))
    }
}
