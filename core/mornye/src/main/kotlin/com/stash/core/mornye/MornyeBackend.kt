package com.stash.core.mornye

import java.io.IOException

/** What [MornyeEngine] needs of the native library, so a test can use a fake. */
interface MornyeBackend {
    /** Whether the library is there. When it is not, every other call is a failure and the feature stays hidden. */
    val isAvailable: Boolean

    /** One call to the engine: the JSON answer. Never throws. */
    fun call(method: String, argsJson: String): String

    /**
     * Reads up to [length] bytes of the song [token] from [offset] into [buffer] at [bufferOffset], waiting at most
     * [waitMs] for bytes still coming in. Returns the count (0 is the end of the song), or [TRY_AGAIN] when none came in
     * time (the song is still downloading: ask again, or give up). Throws [IOException] when it cannot be read: a bad
     * argument, a failed download, a song that is not there.
     */
    @Throws(IOException::class)
    fun readAt(token: String, offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int, waitMs: Int): Int

    companion object {
        /** [readAt]'s answer when the wait ran out. */
        const val TRY_AGAIN = -2
    }
}

/** The real thing: [MornyeNative]. */
object JniMornyeBackend : MornyeBackend {
    override val isAvailable: Boolean get() = MornyeNative.isLoaded

    override fun call(method: String, argsJson: String): String =
        if (MornyeNative.isLoaded) {
            MornyeNative.call(method, argsJson)
        } else {
            """{"failure":"Mornye is not available on this build","trouble":"failed"}"""
        }

    override fun readAt(token: String, offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int, waitMs: Int): Int {
        if (!MornyeNative.isLoaded) throw IOException("Mornye is not available on this build")
        return MornyeNative.readAt(token, offset, buffer, bufferOffset, length, waitMs)
    }
}
