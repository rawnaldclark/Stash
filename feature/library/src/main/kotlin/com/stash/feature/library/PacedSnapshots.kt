package com.stash.feature.library

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformLatest

/**
 * Hands on [latest] only at moments that do not move a list under a finger.
 *
 * The first value goes through at once. After that a newer value is shown:
 *  - when [opened] changes (the screen was opened again, or the sort was picked again): at once;
 *  - otherwise once the list has been at rest for [restMs] ([scrolling] false that long): a gentle
 *    refresh while the user is looking at it, never while they scroll.
 *
 * Values equal to the one shown are dropped. Used for the genres the Library's Genre sort groups
 * by: a background run keeps adding artists' genres, and songs moving between sections mid-scroll
 * would lose the user their place.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <T> pacedSnapshots(
    latest: Flow<T>,
    opened: Flow<Int>,
    scrolling: Flow<Boolean>,
    restMs: Long,
): Flow<T> = flow {
    var shown: T? = null
    var hasShown = false
    var lastOpened: Int? = null
    emitAll(
        combine(latest, opened) { value, open -> value to open }
            .transformLatest { (value, open) ->
                val reopened = lastOpened != null && lastOpened != open
                lastOpened = open
                if (!hasShown || reopened) {
                    shown = value
                    hasShown = true
                    emit(value)
                } else if (value != shown) {
                    // Waits for a rest; a newer value (or an open) cancels this wait and starts its own.
                    awaitRest(scrolling, restMs)
                    shown = value
                    emit(value)
                }
            },
    )
}

/** Suspends until [scrolling] has been false for [restMs] without a break. */
@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun awaitRest(scrolling: Flow<Boolean>, restMs: Long) {
    scrolling
        .transformLatest { isScrolling ->
            if (!isScrolling) {
                delay(restMs)
                emit(Unit)
            }
        }
        .first()
}
