package com.stash.core.mornye

import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.After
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

    /** A wrapper that is not the identity: XOR with a byte, and refuses what another phone wrapped. */
    private class XorWrapper(private val mask: Int) : MornyeKeyWrapper {
        override fun wrap(plain: ByteArray) = byteArrayOf(mask.toByte()) + ByteArray(plain.size) { (plain[it].toInt() xor mask).toByte() }

        override fun unwrap(wrapped: ByteArray): ByteArray {
            require(wrapped.isNotEmpty() && wrapped[0].toInt() == mask) { "another phone's" }
            return ByteArray(wrapped.size - 1) { (wrapped[it + 1].toInt() xor mask).toByte() }
        }
    }

    private fun counting(): () -> ByteArray {
        var n = 0
        return { ByteArray(32) { (++n).toByte() } }
    }

    @Test fun `the key is 32 bytes as 64 hex digits and stays the same`() {
        val key = MornyeMasterKey(File(dir, "mornye.key"), XorWrapper(0x5a), counting())
        val first = key.hex()
        assertThat(first).hasLength(64)
        assertThat(first).matches("[0-9a-f]{64}")
        assertThat(key.hex()).isEqualTo(first)
        // A new object over the same file reads the same key.
        assertThat(MornyeMasterKey(File(dir, "mornye.key"), XorWrapper(0x5a), counting()).hex()).isEqualTo(first)
    }

    @Test fun `the key is never written in plain text`() {
        val file = File(dir, "mornye.key")
        val hex = MornyeMasterKey(file, XorWrapper(0x5a), counting()).hex()
        val plain = ByteArray(32) { (it + 1).toByte() }
        val onDisk = file.readBytes()
        assertThat(onDisk.toList().windowed(32).none { it == plain.toList() }).isTrue()
        assertThat(String(onDisk, Charsets.ISO_8859_1)).doesNotContain(hex)
        assertThat(File(dir, "mornye.key.tmp").exists()).isFalse()
    }

    @Test fun `a key another phone sealed is replaced by a new one`() {
        val file = File(dir, "mornye.key")
        val before = MornyeMasterKey(file, XorWrapper(0x11), counting()).hex()
        val after = MornyeMasterKey(file, XorWrapper(0x22), { ByteArray(32) { 9 } }).hex()
        assertThat(after).isNotEqualTo(before)
        assertThat(after).isEqualTo("09".repeat(32))
        // ...and that one holds from then on.
        assertThat(MornyeMasterKey(file, XorWrapper(0x22), counting()).hex()).isEqualTo(after)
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
