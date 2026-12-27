@file:OptIn(InternalCoroutinesApi::class)

package com.stash.core.testing

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.internal.MainDispatcherFactory
import kotlin.coroutines.CoroutineContext

/**
 * What `Dispatchers.Main` is in a plain unit test before `setMain` and after `resetMain`.
 *
 * A test that builds a view model rarely closes it, so work it had on `Dispatchers.IO` or `Default` can end after the test
 * did and go back to a main thread that is gone. That threw, on a thread no test was watching, and kotlinx-coroutines-test
 * failed whichever test came next (`UncaughtExceptionsBeforeTest`): a red check on a good change, a different test each
 * time. Here such leftovers are dropped: nobody is waiting for them.
 *
 * A test that uses the main thread itself without `setMain` still fails at once, with the same kind of exception.
 *
 * On Robolectric there is a main looper, and Android's own dispatcher is used as before.
 */
internal object MainBetweenTests : MainCoroutineDispatcher() {
    override val immediate: MainCoroutineDispatcher
        get() = also { checkNotTheTestItself() }

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = true.also { checkNotTheTestItself() }

    override fun dispatch(context: CoroutineContext, block: Runnable) = checkNotTheTestItself()

    override fun limitedParallelism(parallelism: Int, name: String?): CoroutineDispatcher = this

    override fun toString() = "Dispatchers.Main, between two tests"

    /** Gradle runs a module's tests on the thread "Test worker" (coroutines add their own name after it). */
    private fun checkNotTheTestItself() = check(!Thread.currentThread().name.startsWith("Test worker")) {
        "Dispatchers.Main was used in a test without Dispatchers.setMain(), or after Dispatchers.resetMain()"
    }
}

/**
 * Found by kotlinx.coroutines through META-INF/services, once its shortcut for apps, which knows Android's factory alone, is
 * off (`kotlinx.coroutines.fast.service.loader`, set for every module's tests by AndroidLibraryConventionPlugin).
 */
internal class MainBetweenTestsFactory : MainDispatcherFactory {
    /** Before Android's (half of the highest), behind kotlinx-coroutines-test's (the highest), which asks the next one. */
    override val loadPriority: Int get() = Int.MAX_VALUE - 1

    override fun createDispatcher(allFactories: List<MainDispatcherFactory>): MainCoroutineDispatcher {
        val others = allFactories.filter { it !== this && it.loadPriority < loadPriority }
        // Android's throws where there is no main looper: everywhere but on Robolectric.
        return runCatching { others.maxBy { it.loadPriority }.createDispatcher(others) }.getOrDefault(MainBetweenTests)
    }
}
