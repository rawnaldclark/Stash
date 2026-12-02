package com.stash.core.addons

import com.google.common.truth.Truth.assertThat
import com.stash.core.mornye.MornyeBackend
import com.stash.core.mornye.MornyeEngine
import com.stash.core.mornye.MornyeLog
import com.stash.core.mornye.MornyeTrouble
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Verifying an extension: the engine takes the callback, the state is read again, and the 1 h pause ends. */
class MornyeVerificationTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun tearDown() {
        scope.cancel()
    }

    /** An engine library whose extension is verified once it is handed [callback]. */
    private class Backend : MornyeBackend {
        override val isAvailable = true
        val calls = CopyOnWriteArrayList<Pair<String, kotlinx.serialization.json.JsonObject>>()
        @Volatile var ready = false
        @Volatile var page: String? = "https://verify.example.org/start"
        @Volatile var callbackUrl = "spotiflac://session-grant"
        @Volatile var failCallback = false
        @Volatile var crashOnVerify: String? = null
        @Volatile var slowCallbackMs = 0L
        @Volatile var slowVerifyMs = 0L

        private fun state() = """{"installed":[{"key":"jio","name":"jio","display_name":"Jio","version":"1","description":"d",
            "enabled":true,"playable":true,"methods":["searchTracks","download"],"repository":"official","installed_at":5,
            "settings":[],"quality_options":[],"global_actions":[],
            "access":{"kind":"verification","verified":$ready,"missing":[],"ready":$ready}}],"catalogue":[],"repositories":[]}"""

        override fun call(method: String, argsJson: String): String {
            val args = Json.parseToJsonElement(argsJson).jsonObject
            calls += method to args
            return when (method) {
                "state" -> state()
                "verify" -> if (slowVerifyMs > 0) Thread.sleep(slowVerifyMs).let { """{"url":"https://verify.example.org/start"}""" } else if (crashOnVerify != null) throw IllegalStateException(crashOnVerify) else if (ready) """{"url":null}""" else """{"url":${page?.let { "\"$it\"" } ?: "null"}}"""
                "isCallback" -> if (slowCallbackMs > 0) Thread.sleep(slowCallbackMs).let { """{"callback":true}""" } else """{"callback":${args["url"]!!.jsonPrimitive.content.startsWith(callbackUrl)}}"""
                "callback" -> {
                    if (failCallback) return """{"failure":"refused","trouble":"failed"}"""
                    ready = true
                    """{"result":{"success":true}}"""
                }
                else -> "{}"
            }
        }

        override fun readAt(token: String, offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int, waitMs: Int) = 0
        fun count(method: String) = calls.count { it.first == method }
    }

    /** A circuit that remembers a reset. */
    private class Gate : AddonRateGate {
        val resets = CopyOnWriteArrayList<String>()
        override suspend fun admit(key: String, paced: Boolean) = true
        override suspend fun onAnswer(key: String) = Unit
        override suspend fun onRateLimited(key: String, retryAfterMs: Long?) = Unit
        override suspend fun onFailure(key: String) = Unit
        override suspend fun reset(key: String) { resets += key }
    }

    private val gate = Gate()
    private val backend = Backend()

    private fun verification(): MornyeVerification {
        val engine = MornyeEngine(
            backend, File("/store"), tmp.newFolder(), { "ab".repeat(32) }, "1",
            dispatcher = Dispatchers.IO, controlDispatcher = Dispatchers.IO, waitDispatcher = Dispatchers.IO,
        )
        runBlocking { engine.refreshState() }
        return MornyeVerification(engine, HttpAddonClient(OkHttpClient(), gate, NoFirstPartyAddons, UnsignedAddons))
    }

    @Test fun `start gives the page when the extension needs one`() = runBlocking<Unit> {
        val start = verification().start("jio")
        assertThat(start).isEqualTo(MornyeVerification.Start.Page("https://verify.example.org/start"))
    }

    @Test fun `a page that is not http or https is refused and nothing is opened`() = runBlocking<Unit> {
        for (page in listOf("intent://x#Intent;end", "file:///x", "javascript:alert(1)", "spotiflac://x")) {
            backend.page = page
            assertThat(verification().start("jio")).isEqualTo(MornyeVerification.Start.Refused)
        }
    }

    @Test fun `on success the engine takes the callback, the state is read again and the pause ends`() = runBlocking<Unit> {
        val v = verification()
        val stateReadsBefore = backend.count("state")
        val outcome = v.finish("jio", "spotiflac://session-grant?code=1")
        assertThat(outcome).isEqualTo(MornyeVerification.Outcome.VERIFIED)
        assertThat(backend.count("callback")).isEqualTo(1)
        assertThat(backend.count("state")).isGreaterThan(stateReadsBefore)
        // The extension's 1 h unauthorized pause ends now: its circuit is reset, under the key a call is paced by.
        assertThat(gate.resets).contains(HttpAddonClient.rateKey(MornyeAddons.idOf("jio")))
    }

    @Test fun `a refused callback changes nothing and forgives nothing`() = runBlocking<Unit> {
        backend.failCallback = true
        val outcome = verification().finish("jio", "spotiflac://session-grant?code=1")
        assertThat(outcome).isEqualTo(MornyeVerification.Outcome.FAILED)
        assertThat(gate.resets).isEmpty()
    }

    @Test fun `going back mid-verify looks again and leaves the extension as it was`() = runBlocking<Unit> {
        val outcome = verification().finish("jio", null)
        assertThat(outcome).isEqualTo(MornyeVerification.Outcome.NOT_YET)
        assertThat(backend.count("callback")).isEqualTo(0)
        assertThat(gate.resets).isEmpty()
        // A page that passed itself while it was open is noticed.
        backend.ready = true
        assertThat(verification().finish("jio", null)).isEqualTo(MornyeVerification.Outcome.VERIFIED)
        assertThat(gate.resets).isNotEmpty()
    }

    @Test fun `the flow opens the page, catches the callback once, and goes back to idle`() = runBlocking<Unit> {
        val flow = MornyeVerifyFlow(verification(), scope)
        val said = CopyOnWriteArrayList<MornyeVerifyFlow.Said>()
        val collecting = scope.launch(start = CoroutineStart.UNDISPATCHED) { flow.said.collect { said += it } }
        flow.open("jio")
        waitFor { flow.state.value is MornyeVerifyFlow.State.Page }
        assertThat(flow.isCallbackNow("spotiflac://session-grant?code=1")).isTrue()
        assertThat(flow.isCallbackNow("https://verify.example.org/next")).isFalse()
        flow.caught("spotiflac://session-grant?code=1")
        flow.caught("spotiflac://session-grant?code=1") // a second catch is ignored
        waitFor { said.isNotEmpty() }
        assertThat(flow.state.value).isEqualTo(MornyeVerifyFlow.State.Idle)
        assertThat(said).containsExactly(MornyeVerifyFlow.Said.DONE)
        assertThat(backend.count("callback")).isEqualTo(1)
        collecting.cancel()
    }

    @Test fun `closing the page mid-verify leaves a clean state`() = runBlocking<Unit> {
        val flow = MornyeVerifyFlow(verification(), scope)
        flow.open("jio")
        waitFor { flow.state.value is MornyeVerifyFlow.State.Page }
        flow.closed()
        assertThat(flow.state.value).isEqualTo(MornyeVerifyFlow.State.Idle)
        // The callback of a page that is gone is nobody's.
        assertThat(flow.isCallbackNow("spotiflac://session-grant?code=1")).isFalse()
        flow.caught("spotiflac://session-grant?code=1")
        waitFor { backend.count("state") >= 3 }
        assertThat(backend.count("callback")).isEqualTo(0)
        assertThat(gate.resets).isEmpty()
        // And it can be opened again.
        flow.open("jio")
        waitFor { flow.state.value is MornyeVerifyFlow.State.Page }
    }

    @Test fun `a refused page is said and never opened by the flow`() = runBlocking<Unit> {
        backend.page = "intent://x#Intent;end"
        val flow = MornyeVerifyFlow(verification(), scope)
        val said = CopyOnWriteArrayList<MornyeVerifyFlow.Said>()
        val collecting = scope.launch(start = CoroutineStart.UNDISPATCHED) { flow.said.collect { said += it } }
        flow.open("jio")
        waitFor { said.isNotEmpty() }
        assertThat(said).containsExactly(MornyeVerifyFlow.Said.REFUSED)
        assertThat(flow.state.value).isEqualTo(MornyeVerifyFlow.State.Idle)
        collecting.cancel()
    }

    @Test fun `an engine call that throws puts the flow back to idle and says it failed`() = runBlocking<Unit> {
        backend.crashOnVerify = "boom at https://secret.example/cb?code=1"
        val flow = MornyeVerifyFlow(verification(), scope)
        val said = CopyOnWriteArrayList<MornyeVerifyFlow.Said>()
        val collecting = scope.launch(start = CoroutineStart.UNDISPATCHED) { flow.said.collect { said += it } }
        flow.open("jio")
        waitFor { said.isNotEmpty() }
        assertThat(said).containsExactly(MornyeVerifyFlow.Said.FAILED)
        assertThat(flow.state.value).isEqualTo(MornyeVerifyFlow.State.Idle)
        // The row is free again: a second tap works once the engine does.
        backend.crashOnVerify = null
        flow.open("jio")
        waitFor { flow.state.value is MornyeVerifyFlow.State.Page }
        collecting.cancel()
    }

    @Test fun `an engine that never gives the page is said to have failed and the row is free again`() = runBlocking<Unit> {
        backend.slowVerifyMs = 3_000
        val flow = MornyeVerifyFlow(verification(), scope, startWaitMs = 100)
        val said = CopyOnWriteArrayList<MornyeVerifyFlow.Said>()
        val collecting = scope.launch(start = CoroutineStart.UNDISPATCHED) { flow.said.collect { said += it } }
        val started = System.nanoTime()
        flow.open("jio")
        waitFor { said.isNotEmpty() }
        // Told at the limit, not when the engine's slow call finally returns.
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(1_000)
        assertThat(said).containsExactly(MornyeVerifyFlow.Said.FAILED)
        assertThat(flow.state.value).isEqualTo(MornyeVerifyFlow.State.Idle)
        collecting.cancel()
    }

    @Test fun `a screen that goes away while opening leaves idle and says nothing`() = runBlocking<Unit> {
        backend.slowVerifyMs = 500
        val own = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val flow = MornyeVerifyFlow(verification(), own)
        val said = CopyOnWriteArrayList<MornyeVerifyFlow.Said>()
        val collecting = scope.launch(start = CoroutineStart.UNDISPATCHED) { flow.said.collect { said += it } }
        flow.open("jio")
        waitFor { backend.count("verify") >= 1 }
        own.cancel()
        waitFor { flow.state.value == MornyeVerifyFlow.State.Idle }
        kotlinx.coroutines.delay(200)
        assertThat(said).isEmpty()
        collecting.cancel()
    }

    @Test fun `a page an action asks for opens only when it is https, and not over another page`() = runBlocking<Unit> {
        val flow = MornyeVerifyFlow(verification(), scope)
        val said = CopyOnWriteArrayList<MornyeVerifyFlow.Said>()
        val collecting = scope.launch(start = CoroutineStart.UNDISPATCHED) { flow.said.collect { said += it } }
        kotlinx.coroutines.delay(200) // the collector is listening before anything is said
        for (bad in listOf("http://x.example/", "about:blank", "javascript:alert(1)", "intent://x#Intent;end", "spotiflac://x")) {
            assertThat(flow.openPage("jio", bad)).isEqualTo(MornyeVerifyFlow.PageOpening.REFUSED)
            assertThat(flow.state.value).isEqualTo(MornyeVerifyFlow.State.Idle)
            kotlinx.coroutines.delay(20)
        }
        waitFor { said.size == 5 }
        assertThat(said.toSet()).containsExactly(MornyeVerifyFlow.Said.REFUSED)
        assertThat(flow.openPage("jio", "https://x.example/auth")).isEqualTo(MornyeVerifyFlow.PageOpening.OPENED)
        assertThat(flow.state.value).isEqualTo(MornyeVerifyFlow.State.Page("jio", "https://x.example/auth"))
        // One page at a time: the second is not opened, and the caller is told so.
        assertThat(flow.openPage("jio", "https://y.example/")).isEqualTo(MornyeVerifyFlow.PageOpening.BUSY)
        assertThat(flow.state.value).isEqualTo(MornyeVerifyFlow.State.Page("jio", "https://x.example/auth"))
        collecting.cancel()
    }

    @Test fun `a second tap while opening changes nothing`() = runBlocking<Unit> {
        val flow = MornyeVerifyFlow(verification(), scope)
        flow.open("jio")
        flow.open("jio")
        waitFor { flow.state.value is MornyeVerifyFlow.State.Page }
        assertThat(backend.count("verify")).isEqualTo(1)
    }

    @Test fun `an engine that is too slow to say is not the callback, and the wait is bounded`() = runBlocking<Unit> {
        val flow = MornyeVerifyFlow(verification(), scope, callbackWaitMs = 100)
        flow.open("jio")
        waitFor { flow.state.value is MornyeVerifyFlow.State.Page }
        backend.slowCallbackMs = 3_000
        val started = System.nanoTime()
        // No answer in time is not a "no": it is null, which the page does not remember.
        assertThat(flow.isCallbackNow("spotiflac://session-grant?code=1")).isNull()
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(1_500)
        flow.release()
        // After release nothing is asked any more: the answer is no even for a callback, and the engine is not called.
        backend.slowCallbackMs = 0
        val asked = backend.count("isCallback")
        assertThat(flow.isCallbackNow("spotiflac://session-grant?code=1")).isNull()
        assertThat(backend.count("isCallback")).isEqualTo(asked)
    }

    @Test fun `what is logged about a failed verification never holds the address`() {
        val url = "https://secret.example/cb?code=1234567890abcdef"
        // Both log lines in MornyeVerification are built with MornyeLog.safe(trouble); the flow logs nothing itself.
        val line = MornyeLog.safe(MornyeTrouble.Failed("could not reach $url"))
        assertThat(line).doesNotContain("secret.example")
        assertThat(line).doesNotContain("1234567890abcdef")
    }

    private suspend fun waitFor(check: () -> Boolean) {
        repeat(300) {
            if (check()) return
            kotlinx.coroutines.delay(10)
        }
        error("never")
    }

}
