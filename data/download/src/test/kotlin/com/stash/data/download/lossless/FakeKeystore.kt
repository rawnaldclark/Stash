package com.stash.data.download.lossless

import com.stash.core.auth.crypto.LoginSeal
import java.security.GeneralSecurityException

/** A stand-in for the phone's Keystore: [key] scrambles, another key does not open it, and [down] answers nothing. */
internal class FakeKeystore(var key: Byte = 0x5A, var down: Boolean = false) {
    val seal = LoginSeal(
        encrypt = { plain -> check(); byteArrayOf(key) + plain.map { (it.toInt() xor key.toInt()).toByte() } },
        decrypt = { sealed ->
            check()
            if (sealed.firstOrNull() != key) throw GeneralSecurityException("decryption failed")
            ByteArray(sealed.size - 1) { (sealed[it + 1].toInt() xor key.toInt()).toByte() }
        },
    )

    private fun check() { if (down) throw java.security.ProviderException("Keystore down") }
}
