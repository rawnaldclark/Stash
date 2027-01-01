package com.stash.core.data.prefs

/**
 * The bottom bar's tabs, in their default order. The names match the app's TopLevelDestination,
 * which the app maps to by name; the order is also stored by name.
 */
enum class NavTab { HOME, LIBRARY, SEARCH, SYNC, SETTINGS }

/**
 * A full order from the [stored] names: unknown and repeated names are dropped, and any tab the
 * stored order doesn't have (none saved yet, or a tab added since) goes at the end.
 */
fun effectiveNavOrder(stored: List<String>): List<NavTab> =
    (stored.mapNotNull { name -> NavTab.entries.firstOrNull { it.name == name } } + NavTab.entries).distinct()
