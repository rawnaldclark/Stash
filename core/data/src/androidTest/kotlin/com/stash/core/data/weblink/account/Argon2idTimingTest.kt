package com.stash.core.data.weblink.account

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * How long the account's Argon2id takes on a real phone (plan 2026-11-29 "Argon2id": the default `m = 64 MiB, t = 3, p = 1`
 * if it takes about 3 seconds or less on the slowest supported phone, else the fallback `32 MiB, t = 4`). Run it on the
 * Pixel 5 and read the two `ARGON2ID_TIMING` lines:
 *
 * ```
 * gradlew :core:data:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.stash.core.data.weblink.account.Argon2idTimingTest
 * adb -s <serial> logcat -d -s Argon2idTiming
 * ```
 *
 * Each setting runs once to warm up and three times timed; the line gives the three times and their median. It also checks
 * the first vector's root, so a wrong answer on the device's runtime fails the test instead of timing nonsense.
 */
@RunWith(AndroidJUnit4::class)
class Argon2idTimingTest {
    private val argon2 = BouncyCastleArgon2id()
    private val password = AccountCrypto.passwordBytes("correct horse battery staple")
    private val salt = ByteArray(16) { it.toByte() }

    @Test fun defaultParameters_64MiB_3passes() = time(memoryKib = 65536, passes = 3)

    @Test fun fallbackParameters_32MiB_4passes() = time(memoryKib = 32768, passes = 4)

    @Test fun firstVector_rootMatches() {
        // account-vectors.json, "the default parameters": the root for this password and salt 00..0f.
        val root = argon2.hash(password, salt, 65536, 3, 1, 32)
        assertEquals("DRo8ZSPI8G5OCvnFFapbVEjP69aDjy1Sw9i2743cPC4", com.stash.core.data.weblink.Base64Url.encode(root))
    }

    private fun time(memoryKib: Int, passes: Int) {
        argon2.hash(password, salt, memoryKib, passes, 1, 32)
        val times = (1..3).map {
            val start = System.nanoTime()
            argon2.hash(password, salt, memoryKib, passes, 1, 32)
            (System.nanoTime() - start) / 1_000_000
        }
        Log.i(
            TAG,
            "ARGON2ID_TIMING ${Build.MODEL} (API ${Build.VERSION.SDK_INT}) m=${memoryKib / 1024}MiB t=$passes p=1: " +
                "${times.joinToString(" ms, ")} ms (median ${times.sorted()[1]} ms)",
        )
    }

    private companion object {
        const val TAG = "Argon2idTiming"
    }
}
