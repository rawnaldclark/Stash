package com.stash.data.cloud

/** A library no restore ever swapped, for the tests that aren't about restores. */
internal fun unrestoredLibrary() = LibraryAtStart(swaps = { 0L }, firstCount = { 0L })
