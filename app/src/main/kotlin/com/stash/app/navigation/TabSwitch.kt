package com.stash.app.navigation

/**
 * Whether choosing the tab [dest] goes back down to it, rather than switching: it is under the page showing. Its own pages
 * are on it, or another tab's are (Sync's Connect opens Accounts, with Settings under it). A switch would save that whole
 * stack as [dest]'s and bring it straight back: a button that does nothing.
 *
 * [stack] is the routes from the bottom up. The [start] tab is under every other, so for it only its own pages count.
 */
internal fun goesDownTo(dest: String?, stack: List<String?>, tabs: Set<String?>, start: String?): Boolean =
    when {
        dest == null || stack.lastOrNull() == dest -> false
        dest == start -> stack.lastOrNull { it in tabs } == dest
        else -> dest in stack
    }
