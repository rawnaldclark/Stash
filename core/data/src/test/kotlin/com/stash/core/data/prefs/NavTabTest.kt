package com.stash.core.data.prefs

import org.junit.Assert.assertEquals
import org.junit.Test

class NavTabTest {
    @Test
    fun `nothing stored is the default order`() {
        assertEquals(NavTab.entries.toList(), effectiveNavOrder(emptyList()))
    }

    @Test
    fun `unknown and repeated names are dropped and missing tabs go at the end`() {
        assertEquals(
            listOf(NavTab.SYNC, NavTab.HOME, NavTab.LIBRARY, NavTab.SEARCH, NavTab.SETTINGS),
            effectiveNavOrder(listOf("SYNC", "GONE", "SYNC", "HOME")),
        )
    }
}
