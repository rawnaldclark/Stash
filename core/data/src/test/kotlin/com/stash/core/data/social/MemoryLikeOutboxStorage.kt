package com.stash.core.data.social

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.updateAndGet

/** The outbox in memory: the coordinator's tests run on virtual time, which a DataStore's real IO thread would not follow. */
internal class MemoryLikeOutboxStorage(initial: LikeOutboxState = LikeOutboxState()) : LikeOutboxStorage {
    private val flow = MutableStateFlow(initial)

    /** A restore has swapped the library: nothing waits any more, as in the file. */
    @Volatile var swapped = false
    override fun swapped(): Boolean = swapped
    override val state: Flow<LikeOutboxState> = flow.map { if (swapped) LikeOutboxState() else it }
    override suspend fun update(transform: (LikeOutboxState) -> LikeOutboxState): LikeOutboxState = flow.updateAndGet(transform)
    val now: LikeOutboxState get() = flow.value
}

/** Who is signed in on each service: nobody known, unless a test says so. */
internal class FakeLikeAccounts(var signedIn: Map<Destination, String> = emptyMap()) : LikeAccounts {
    override suspend fun current(destination: Destination, ask: Boolean): String? = signedIn[destination]
    override suspend fun meantFor(destination: Destination): String? = signedIn[destination]
}

/** A scheduler that records what was asked of WorkManager and is as online as the test says. */
internal class FakeLikeMirrorScheduler(var isOnline: Boolean = true) : LikeMirrorScheduler {
    val scheduled = mutableListOf<Long>()
    private var onBack: (() -> Unit)? = null
    override fun schedule(delayMs: Long) {
        scheduled += delayMs
    }
    override fun online(): Boolean = isOnline
    override fun watchConnectivity(onBack: () -> Unit) {
        this.onBack = onBack
    }

    /** The phone's connection comes back. */
    fun backOnline() {
        isOnline = true
        onBack?.invoke()
    }
}
