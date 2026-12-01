package com.stash.core.mornye

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Seals bytes with a key that never leaves this phone. */
interface MornyeKeyWrapper {
    fun wrap(plain: ByteArray): ByteArray

    /** Throws when [wrapped] cannot be opened (a different phone's, or a Keystore key that is gone). */
    fun unwrap(wrapped: ByteArray): ByteArray
}

/**
 * The 32-byte key the engine seals what extensions keep (logins, sessions) with. It is drawn at random once and kept
 * in `no_backup/mornye.key`, sealed by an Android Keystore key ([AndroidKeystoreKeyWrapper]): a copy of the file is
 * useless on another phone. If the file cannot be opened (the Keystore key is gone), a new key replaces it: what was
 * sealed with the old one is unreadable, and each extension asks for its sign-in again.
 */
class MornyeMasterKey(
    private val file: File,
    private val wrapper: MornyeKeyWrapper,
    private val random: () -> ByteArray = { ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) } },
) {
    /** The key as 64 hex digits (what the engine takes). Made on first use. */
    @Synchronized
    fun hex(): String {
        val existing = runCatching { wrapper.unwrap(file.readBytes()) }.getOrNull()
        val key = existing?.takeIf { it.size == KEY_BYTES } ?: random().also { fresh ->
            check(fresh.size == KEY_BYTES) { "the master key is $KEY_BYTES bytes" }
            file.parentFile?.mkdirs()
            val temporary = File(file.path + ".tmp")
            temporary.writeBytes(wrapper.wrap(fresh))
            try {
                // Replaces a key that could not be opened; written whole or not at all.
                Files.move(
                    temporary.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (e: java.io.IOException) {
                temporary.delete()
                throw IllegalStateException("Cannot keep the Mornye key", e)
            }
        }
        return key.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val KEY_BYTES = 32
    }
}

/** AES-GCM with a key in the Android Keystore; the output is the 12-byte IV followed by the sealed bytes. */
class AndroidKeystoreKeyWrapper(private val alias: String = "stash_mornye_master") : MornyeKeyWrapper {
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    override fun wrap(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, key()) }
        return cipher.iv + cipher.doFinal(plain)
    }

    override fun unwrap(wrapped: ByteArray): ByteArray {
        require(wrapped.size > IV_BYTES) { "too short" }
        val cipher = Cipher.getInstance(TRANSFORM).apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, wrapped, 0, IV_BYTES))
        }
        return cipher.doFinal(wrapped, IV_BYTES, wrapped.size - IV_BYTES)
    }

    private companion object {
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
