package com.stash.core.data.weblink.account

import javax.inject.Inject
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters

/**
 * Argon2id (RFC 9106, version 0x13, no secret, no associated data): the one slow step of an account's sign-in. Behind an
 * interface so the implementation can be swapped after the timing check on the slowest phone (plan 2026-11-29 "Argon2id")
 * without touching [AccountCrypto]. Blocking and memory-hungry by design: callers run it off the main thread
 * ([AccountCrypto.derivePassword] is called on `Dispatchers.Default`).
 */
fun interface Argon2id {
    /**
     * @param password the password's bytes ([AccountCrypto.passwordBytes]).
     * @param salt the account's 16-byte salt.
     * @param memoryKib `m`, in KiB (65536 = 64 MiB).
     * @param passes `t`.
     * @param lanes `p`.
     * @param length bytes wanted (32 for the account's root).
     * @throws OutOfMemoryError when the phone can't give `m` (the caller reports it; nothing is derived).
     */
    fun hash(password: ByteArray, salt: ByteArray, memoryKib: Int, passes: Int, lanes: Int, length: Int): ByteArray
}

/**
 * Bouncy Castle's pure-Java Argon2 (`bcprov-jdk18on`, lightweight API: no JCE provider is registered). Pure JVM, so there is
 * no native library to align to 16 KB pages. It fills the lanes one after another on the calling thread, which gives the
 * same bytes as a threaded implementation (the vectors' `p` is 1 anyway).
 */
class BouncyCastleArgon2id @Inject constructor() : Argon2id {
    override fun hash(password: ByteArray, salt: ByteArray, memoryKib: Int, passes: Int, lanes: Int, length: Int): ByteArray {
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withMemoryAsKB(memoryKib)
            .withIterations(passes)
            .withParallelism(lanes)
            .withSalt(salt)
            .build()
        val out = ByteArray(length)
        Argon2BytesGenerator().apply { init(params) }.generateBytes(password, out)
        return out
    }
}
