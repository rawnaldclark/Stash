package com.stash.app.navigation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which tab presses go back down the open pages, and which switch. */
class TabSwitchTest {

    private val tabs = setOf<String?>("home", "search", "library", "sync", "settings")

    private fun down(dest: String, vararg stack: String) = goesDownTo(dest, listOf(null) + stack, tabs, start = "home")

    @Test fun `a tab under its own page is gone back to`() = assertTrue(down("search", "home", "search", "album"))

    @Test fun `Sync is gone back to from the Accounts it opened`() = assertTrue(down("sync", "home", "sync", "settings", "accounts"))

    @Test fun `another tab is a switch`() = assertFalse(down("library", "home", "search", "album"))

    @Test fun `Home under another tab is a switch, which keeps that tab's pages`() {
        assertFalse(down("home", "home", "search", "album"))
        assertFalse(down("home", "home", "settings", "accounts"))
    }

    @Test fun `Home under its own page is gone back to`() = assertTrue(down("home", "home", "album"))

    @Test fun `the tab showing is neither`() = assertFalse(down("sync", "home", "sync"))
}
