package com.stash.core.mornye

import com.google.common.truth.Truth.assertThat
import java.io.File
import java.io.IOException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

class MornyeMasterKeyTest {
    private lateinit var dir: File

    @Before fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "mornye-key-${System.nanoTime()}").apply { mkdirs() }
    }

    @After fun tearDown() {
        dir.deleteRecursively()
    }

    /**
     * A wrapper that is not the identity (XOR with a byte) and counts what it is asked. [failure] is thrown by `unwrap`
     * when it is set, to stand in for each way the Keystore can fail.
     */
    private class XorWrapper(private val mask: Int, var failure: Exception? = null) : MornyeKeyWrapper {
        var wraps = 0
        var unwraps = 0

        override fun wrap(plain: ByteArray): ByteArray {
            wraps++
            return byteArrayOf(mask.toByte()) + ByteArray(plain.size) { (plain[it].toInt() xor mask).toByte() }
        }

        override fun unwrap(wrapped: ByteArray): ByteArray {
            unwraps++
            failure?.let { throw it }
            // Another phone's: its bytes do not pass the check.
            if (wrapped.isEmpty() || wrapped[0].toInt() != mask) throw AEADBadTagException("another phone's")
            return ByteArray(wrapped.size - 1) { (wrapped[it + 1].toInt() xor mask).toByte() }
        }
    }

    private fun counting(): () -> ByteArray {
        var n = 0
        return { ByteArray(32) { (++n).toByte() } }
    }

    private val file get() = File(dir, "mornye.key")

    @Test fun `the key is 32 bytes as 64 hex digits and stays the same`() {
        val key = MornyeMasterKey(file, XorWrapper(0x5a), counting())
        val first = key.hex()
        assertThat(first).hasLength(64)
        assertThat(first).matches("[0-9a-f]{64}")
        assertThat(key.hex()).isEqualTo(first)
        // A new object over the same file reads the same key.
        assertThat(MornyeMasterKey(file, XorWrapper(0x5a), counting()).hex()).isEqualTo(first)
        assertThat(key.replaced).isFalse()
    }

    @Test fun `a key is made only when the file is missing`() {
        val wrapper = XorWrapper(0x5a)
        val key = MornyeMasterKey(file, wrapper, counting())
        key.hex()
        key.hex()
        key.hex()
        assertThat(wrapper.wraps).isEqualTo(1)
    }

    @Test fun `the key is never written in plain text`() {
        val hex = MornyeMasterKey(file, XorWrapper(0x5a), counting()).hex()
        val plain = ByteArray(32) { (it + 1).toByte() }
        val onDisk = file.readBytes()
        assertThat(onDisk.toList().windowed(32).none { it == plain.toList() }).isTrue()
        assertThat(String(onDisk, Charsets.ISO_8859_1)).doesNotContain(hex)
        assertThat(File(dir, "mornye.key.tmp").exists()).isFalse()
    }

    @Test fun `a key that can never be opened again is replaced, and the replacement is announced`() {
        val before = MornyeMasterKey(file, XorWrapper(0x11), counting()).hex()
        val replacing = MornyeMasterKey(file, XorWrapper(0x22), { ByteArray(32) { 9 } })
        val after = replacing.hex()
        assertThat(after).isNotEqualTo(before)
        assertThat(after).isEqualTo("09".repeat(32))
        assertThat(replacing.replaced).isTrue()
        // ...and that one holds from then on.
        val later = MornyeMasterKey(file, XorWrapper(0x22), counting())
        assertThat(later.hex()).isEqualTo(after)
        assertThat(later.replaced).isFalse()
    }

    @Test fun `each way the Keystore key is lost for good replaces the key`() {
        val lost = listOf(
            MornyeKeyLost("alias gone"),
            AEADBadTagException("tag"),
            UnrecoverableKeyException("key"),
        )
        for (failure in lost) {
            file.delete()
            MornyeMasterKey(file, XorWrapper(0x33), counting()).hex()
            val key = MornyeMasterKey(file, XorWrapper(0x33, failure), { ByteArray(32) { 7 } })
            assertThat(key.hex()).isEqualTo("07".repeat(32))
            assertThat(key.replaced).isTrue()
        }
    }

    @Test fun `a hiccup in the Keystore never replaces a good key`() {
        val good = MornyeMasterKey(file, XorWrapper(0x44), counting()).hex()
        val bytesBefore = file.readBytes()
        for (failure in listOf(IOException("keystore busy"), IllegalStateException("locked"), RuntimeException("transient"))) {
            val key = MornyeMasterKey(file, XorWrapper(0x44, failure), { ByteArray(32) { 1 } })
            val thrown = assertThrows(failure.javaClass) { key.hex() }
            assertThat(thrown).isSameInstanceAs(failure)
            assertThat(key.replaced).isFalse()
            // The file is exactly as it was.
            assertThat(file.readBytes().toList()).isEqualTo(bytesBefore.toList())
        }
        // And once the Keystore answers again, the same key comes back.
        assertThat(MornyeMasterKey(file, XorWrapper(0x44), counting()).hex()).isEqualTo(good)
    }

    @Test fun `the engine's folder and key file are under no_backup`() {
        val noBackup = File(dir, "no_backup")
        assertThat(MornyePaths.root(noBackup).parentFile).isEqualTo(noBackup)
        assertThat(MornyePaths.keyFile(noBackup).parentFile).isEqualTo(noBackup)
        // The names the backup rules list (app/src/main/res/xml/data_extraction_rules.xml, DatabaseBackupManager).
        assertThat(MornyePaths.root(noBackup).name).isEqualTo("mornye")
        assertThat(MornyePaths.keyFile(noBackup).name).isEqualTo("mornye.key")
    }
}
