package com.stash.core.mornye

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Seals bytes with a key that never leaves this phone. */
interface MornyeKeyWrapper {
    /** Seals [plain]; makes the Keystore key if there is none yet. */
    fun wrap(plain: ByteArray): ByteArray

    /**
     * Opens [wrapped]. Never makes a key. Throws [MornyeKeyLost] (or `AEADBadTagException`,
     * `KeyPermanentlyInvalidatedException`, `UnrecoverableKeyException`) when the sealed bytes can never be opened again
     * on this phone, and anything else (a Keystore that is busy or locked, an I/O error) when it may work next time.
     */
    fun unwrap(wrapped: ByteArray): ByteArray
}

/** The Keystore key that sealed the master key is not there any more. */
class MornyeKeyLost(message: String) : Exception(message)

/**
 * The 32-byte key the engine seals what extensions keep (logins, sessions) with. It is drawn at random once and kept in
 * `no_backup/mornye.key`, sealed by an Android Keystore key ([AndroidKeystoreKeyWrapper]): a copy of the file is useless
 * on another phone.
 *
 * A key is made only when the file is missing. A file that cannot be opened is replaced only when it never can be (the
 * Keystore key is gone, was invalidated, or the sealed bytes fail their check): what was sealed with the old key is then
 * unreadable, each extension asks for its sign-in again, and [replaced] says so (a screen may tell the person). Any other
 * failure (a Keystore that is momentarily unavailable) is thrown and the file is left alone: a good key is never
 * thrown away for a hiccup.
 */
class MornyeMasterKey(
    private val file: File,
    private val wrapper: MornyeKeyWrapper,
    private val random: () -> ByteArray = { ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) } },
) {
    /** True once a key had to be made anew because the old one could never be opened again. */
    @Volatile
    var replaced: Boolean = false
        private set

    /** The key as 64 hex digits (what the engine takes). Made on first use. */
    @Synchronized
    fun hex(): String {
        val key = if (file.isFile) {
            try {
                wrapper.unwrap(file.readBytes()).also { check(it.size == KEY_BYTES) { "the Mornye key has the wrong size" } }
            } catch (e: Exception) {
                if (!lostForGood(e)) throw e
                // No URL, no key, no path: only that it happened and why in a word.
                Log.w(TAG, "the Mornye key could not be opened again (${e.javaClass.simpleName}); a new one replaces it")
                replaced = true
                create()
            }
        } else {
            create()
        }
        return key.joinToString("") { "%02x".format(it) }
    }

    private fun lostForGood(e: Exception): Boolean =
        e is MornyeKeyLost ||
            e is AEADBadTagException ||
            e is KeyPermanentlyInvalidatedException ||
            e is UnrecoverableKeyException

    private fun create(): ByteArray {
        val fresh = random()
        check(fresh.size == KEY_BYTES) { "the master key is $KEY_BYTES bytes" }
        file.parentFile?.mkdirs()
        val temporary = File(file.path + ".tmp")
        try {
            FileOutputStream(temporary).use { out ->
                out.write(wrapper.wrap(fresh))
                // On the disk before it becomes the key: a crash then never leaves a half-written one.
                out.fd.sync()
            }
            Files.move(
                temporary.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: Exception) {
            temporary.delete()
            throw IllegalStateException("Cannot keep the Mornye key", e)
        }
        return fresh
    }

    companion object {
        const val KEY_BYTES = 32
        private const val TAG = "MornyeKey"
    }
}

/** AES-GCM with a key in the Android Keystore; the output is the 12-byte IV followed by the sealed bytes. */
class AndroidKeystoreKeyWrapper(private val alias: String = "stash_mornye_master") : MornyeKeyWrapper {
    private fun store(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun makeKey(): SecretKey {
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
        val key = (store().getKey(alias, null) as? SecretKey) ?: makeKey()
        val cipher = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, key) }
        return cipher.iv + cipher.doFinal(plain)
    }

    override fun unwrap(wrapped: ByteArray): ByteArray {
        if (wrapped.size <= IV_BYTES) throw AEADBadTagException("the sealed key is too short")
        val key = (store().getKey(alias, null) as? SecretKey) ?: throw MornyeKeyLost("the Keystore key is gone")
        val cipher = Cipher.getInstance(TRANSFORM).apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, wrapped, 0, IV_BYTES))
        }
        return cipher.doFinal(wrapped, IV_BYTES, wrapped.size - IV_BYTES)
    }

    private companion object {
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
