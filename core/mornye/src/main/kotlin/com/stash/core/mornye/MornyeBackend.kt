package com.stash.core.mornye

import java.io.IOException

/** What [MornyeEngine] needs of the native library, so a test can use a fake. */
interface MornyeBackend {
    /** Whether the library is there. When it is not, every other call is a failure and the feature stays hidden. */
    val isAvailable: Boolean

    /** One call to the engine: the JSON answer. Never throws. */
    fun call(method: String, argsJson: String): String

    /** Bytes of a song being played; throws [IOException] when it cannot be read. */
    @Throws(IOException::class)
    fun readAt(token: String, offset: Long, buffer: ByteArray, length: Int): Int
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

    override fun readAt(token: String, offset: Long, buffer: ByteArray, length: Int): Int {
        if (!MornyeNative.isLoaded) throw IOException("Mornye is not available on this build")
        return MornyeNative.readAt(token, offset, buffer, length)
    }
}
