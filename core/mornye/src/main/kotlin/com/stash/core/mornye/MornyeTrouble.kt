package com.stash.core.mornye

/**
 * Why asking an extension failed, in the kinds the app acts on. They are the engine's own (`stash_mornye::Trouble`):
 * the chain of sources treats each differently (a miss, a retry later, a sign-in to pass, a failure that counts
 * toward the breaker).
 */
sealed class MornyeTrouble(open val message: String) {
    /** The extension tried and failed (counts toward the source's breaker). */
    data class Failed(override val message: String) : MornyeTrouble(message)

    /** The extension cannot give this song: the queue moves on. */
    data class Unavailable(override val message: String) : MornyeTrouble(message)

    /** Its service is limiting requests: ask again in [seconds]. */
    data class RateLimited(val seconds: Long, override val message: String) : MornyeTrouble(message)

    /** A person must pass its verification page, or sign in, first; [url] is the page when known. */
    data class Verify(val url: String?, override val message: String) : MornyeTrouble(message)

    /** The extension is not installed, or is switched off. */
    data class Missing(override val message: String) : MornyeTrouble(message)
}

/** A failed call, as an exception. Cancellation is never wrapped in it. */
class MornyeException(val trouble: MornyeTrouble) : Exception(trouble.message)
