package com.stash.core.addons

import com.google.common.truth.Truth.assertThat
import com.stash.core.mornye.MornyeAccess
import com.stash.core.mornye.MornyeExtension
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import org.junit.After
import org.junit.Test

/** The one notice that an extension has to be verified again: which one, when, and never twice for the same time. */
class MornyeRunOutTest {
    private class Kept(@Volatile var keys: Set<String> = emptySet()) : MornyeRunOut.Store {
        override fun read() = keys
        override fun write(keys: Set<String>) { this.keys = keys }
    }

    private val verified = MornyeAccess("verification", verified = true, missing = emptyList(), ready = true)
    private val ranOut = MornyeAccess("verification", verified = false, missing = emptyList(), ready = false, ranOut = true)
    private val never = MornyeAccess("verification", verified = false, missing = emptyList(), ready = false)

    private fun extension(key: String, access: MornyeAccess, enabled: Boolean = true) = MornyeExtension(
        key = key, name = key, displayName = key.replaceFirstChar { it.uppercase() }, version = "1", description = "", enabled = enabled,
        playable = true, methods = emptyList(), repository = null, installedAt = 1, settings = JsonNull, qualityOptions = JsonNull,
        globalActions = JsonNull, access = access,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val installed = MutableStateFlow<List<MornyeExtension>>(emptyList())

    @After fun tearDown() = scope.cancel()

    private fun MornyeRunOut.said(expected: MornyeRunOut.RanOut?) = runBlocking { withTimeout(5_000) { pending.first { it == expected } } }

    @Test fun `an extension whose verification ran out is told about once, by the name Settings shows`() {
        val kept = Kept()
        val notices = MornyeRunOut(installed, kept).apply { start(scope) }
        installed.value = listOf(extension("tidal", verified), extension("amazon", verified))
        notices.said(null)

        installed.value = listOf(extension("tidal", ranOut), extension("amazon", ranOut))
        notices.said(MornyeRunOut.RanOut("tidal", "Tidal"))
        notices.told("tidal")
        notices.said(MornyeRunOut.RanOut("amazon", "Amazon"))
        notices.told("amazon")
        notices.said(null)
        assertThat(kept.keys).containsExactly("tidal", "amazon")
    }

    @Test fun `after a restart it is not told again, until it was verified and ran out once more`() {
        val kept = Kept(setOf("tidal"))
        val notices = MornyeRunOut(installed, kept).apply { start(scope) }
        // Nothing is read yet: an empty list says nothing about anyone.
        notices.said(null)
        installed.value = listOf(extension("tidal", ranOut))
        notices.said(null)
        assertThat(kept.keys).containsExactly("tidal")

        installed.value = listOf(extension("tidal", verified))
        runBlocking { withTimeout(5_000) { while (kept.keys.isNotEmpty()) kotlinx.coroutines.delay(5) } }
        installed.value = listOf(extension("tidal", ranOut))
        notices.said(MornyeRunOut.RanOut("tidal", "Tidal"))
    }

    @Test fun `one that was never verified, or is off, is not a notice, and nothing is said before what was told is read`() {
        val notices = MornyeRunOut(installed, Kept())
        installed.value = listOf(extension("tidal", ranOut))
        assertThat(runBlocking { withTimeoutOrNull(200) { notices.pending.first() } }).isNull()

        assertThat(MornyeRunOut.hasRunOut(extension("tidal", ranOut))).isTrue()
        assertThat(MornyeRunOut.hasRunOut(extension("tidal", never))).isFalse()
        assertThat(MornyeRunOut.hasRunOut(extension("tidal", ranOut, enabled = false))).isFalse()
        assertThat(MornyeRunOut.hasRunOut(extension("tidal", verified))).isFalse()
    }
}
