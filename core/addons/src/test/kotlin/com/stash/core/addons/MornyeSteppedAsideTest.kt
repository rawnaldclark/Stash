package com.stash.core.addons

import com.google.common.truth.Truth.assertThat
import com.stash.addons.contract.AddonKind
import com.stash.addons.contract.Manifest
import com.stash.addons.contract.StreamRequest
import com.stash.addons.contract.Tier
import com.stash.core.mornye.MornyeBackend
import com.stash.core.mornye.MornyeEngine
import com.stash.core.mornye.MornyePlays
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The transport's time rules: a search that hangs is abandoned at its limit; no time left is "stepped aside", not a miss. */
class MornyeSteppedAsideTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun tearDown() {
        scope.cancel()
    }

    /** A native library whose search blocks for [searchMs] (it cannot be interrupted, like the real one). */
    private class SlowBackend(val searchMs: Long) : MornyeBackend {
        override val isAvailable = true
        val calls = CopyOnWriteArrayList<String>()
        override fun call(method: String, argsJson: String): String {
            calls += method
            if (method == "details") {
                Thread.sleep(searchMs)
                return if ("gone" in argsJson) """{"track":null}""" else """{"track":{"id":"B1","name":"Yellow","artists":"Coldplay","duration_ms":266000}}"""
            }
            if (method == "search") {
                Thread.sleep(searchMs)
                return """{"tracks":[]}"""
            }
            if (method == "state") {
                return """{"installed":[{"key":"jio","name":"jio","display_name":"Jio","version":"1","description":"d",
                    "enabled":true,"playable":true,"methods":["searchTracks","download"],"repository":"official","installed_at":5,
                    "settings":[],"quality_options":[{"id":"AAC_320","kind":"lossy","label":"AAC 320 kbps"}],"global_actions":[],
                    "access":{"kind":"none","verified":true,"missing":[],"ready":true}}],"catalogue":[],"repositories":[]}"""
            }
            return "{}"
        }

        override fun readAt(token: String, offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int, waitMs: Int) = 0
    }

    private fun transport(backend: SlowBackend): EngineMornyeTransport {
        val engine = MornyeEngine(
            backend, File("/store"), tmp.newFolder("ready"), { "ab".repeat(32) }, "1",
            dispatcher = Dispatchers.IO, controlDispatcher = Dispatchers.IO, waitDispatcher = Dispatchers.IO,
        )
        runBlocking { engine.refreshState() }
        return EngineMornyeTransport(engine, MornyePlays(engine, scope), com.stash.core.mornye.MornyeKeeper(engine)).apply { searchLimitMs = 200 }
    }

    private fun addon() = InstalledAddon(
        base = "mornye://jio",
        manifest = Manifest(stash = 1, id = "mornye.jio", name = "Jio", version = "1", kind = AddonKind.PHONE, resources = listOf("search", "stream")),
        dialect = AddonDialect.MORNYE,
    )

    @Test fun `a search that hangs is abandoned at its limit, and the play moves on`() = runBlocking<Unit> {
        val backend = SlowBackend(searchMs = 3_000)
        val transport = transport(backend)
        val started = System.nanoTime()
        val thrown = runCatching { transport.search(addon(), "x", 5) }.exceptionOrNull()
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertThat(thrown).isInstanceOf(com.stash.core.mornye.MornyeException::class.java)
        assertThat(tookMs).isLessThan(1_500)
    }

    @Test fun `an extension that has to be verified again leaves the sources, however its failure is worded`() = runBlocking<Unit> {
        val words = listOf(
            """"failure":"Jio needs verification","trouble":"verify","url":null""",
            """"failure":"Verification required","trouble":"failed"""", // Amazon Music's
            """"failure":"Signed-session bootstrap returned HTTP 429","trouble":"failed"""",
            """"failure":"busy","trouble":"rate_limited","seconds":60""",
        )
        for (said in words) {
            val backend = object : MornyeBackend {
                val real = SlowBackend(0)
                override val isAvailable = true
                var ended = false
                override fun call(method: String, argsJson: String): String = when (method) {
                    "startDownload" -> "{$said}".also { ended = true }
                    "state" -> real.call(method, argsJson).replace(""""verified":true,"missing":[],"ready":true""", """"verified":${!ended},"missing":[],"ready":${!ended}""")
                    else -> real.call(method, argsJson)
                }
                override fun readAt(token: String, offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int, waitMs: Int) = 0
            }
            val engine = MornyeEngine(
                backend, File("/store"), tmp.newFolder(), { "ab".repeat(32) }, "1",
                dispatcher = Dispatchers.IO, controlDispatcher = Dispatchers.IO, waitDispatcher = Dispatchers.IO,
            )
            engine.refreshState()
            assertThat(MornyeAddons.toAddon(engine.installed.value.single(), off = emptySet())).isNotNull()
            val transport = EngineMornyeTransport(engine, MornyePlays(engine, scope), com.stash.core.mornye.MornyeKeeper(engine))
            val request = StreamRequest(Tier.HIGH, Tier.HIGH)
            assertThat(runCatching { transport.stream(addon(), "s1", request) }.exceptionOrNull()).isInstanceOf(com.stash.core.mornye.MornyeException::class.java)
            assertThat(MornyeAddons.toAddon(engine.installed.value.single(), off = emptySet())).isNull()
        }
    }

    @Test fun `one song's details come back as a track, and nothing said of it as none`() = runBlocking<Unit> {
        val transport = transport(SlowBackend(0))
        val said = transport.details(addon(), "B1", 5_000)!!
        assertThat(said.durationMs).isEqualTo(266_000)
        assertThat(said.title).isEqualTo("Yellow")
        assertThat(transport.details(addon(), "gone", 5_000)).isNull()
    }

    @Test fun `details that take too long step aside, and so does what is asked meanwhile`() = runBlocking<Unit> {
        val transport = transport(SlowBackend(searchMs = 1_500))
        assertThat(runCatching { transport.details(addon(), "B1", 100) }.exceptionOrNull()).isInstanceOf(SteppedAsideException::class.java)
        val startedAt = System.nanoTime()
        assertThat(runCatching { transport.details(addon(), "B2", 5_000) }.exceptionOrNull()).isInstanceOf(SteppedAsideException::class.java)
        assertThat((System.nanoTime() - startedAt) / 1_000_000).isLessThan(500)
    }

    @Test fun `no time left, or too little to start a download, is stepped aside`() = runBlocking<Unit> {
        val transport = transport(SlowBackend(0))
        // 45 s deadline, started 38 s ago: 7 s left, 10 s reserved -> no preparation budget.
        val late = ResolveDeadline(45_000, startedNanos = System.nanoTime() - 38_000_000_000L)
        val none = runCatching { withContext(late) { transport.stream(addon(), "t1", StreamRequest(Tier.HIGH, Tier.HIGH)) } }.exceptionOrNull()
        assertThat(none).isInstanceOf(SteppedAsideException::class.java)
        // 3 s of budget (13 s left): under the 4 s minimum, so not started either.
        val little = ResolveDeadline(45_000, startedNanos = System.nanoTime() - 32_000_000_000L)
        val few = runCatching { withContext(little) { transport.stream(addon(), "t1", StreamRequest(Tier.HIGH, Tier.HIGH)) } }.exceptionOrNull()
        assertThat(few).isInstanceOf(SteppedAsideException::class.java)
    }

    @Test fun `the minimum is four seconds`() {
        assertThat(EngineMornyeTransport.MIN_PREPARE_MS).isEqualTo(4_000)
    }

    @Test fun `while an abandoned search still runs, the next search of that extension steps aside at once`() = runBlocking<Unit> {
        val backend = SlowBackend(searchMs = 1_500)
        val transport = transport(backend)
        runCatching { transport.search(addon(), "x", 5) } // abandoned at 200 ms; the native call goes on
        val startedAt = System.nanoTime()
        val second = runCatching { transport.search(addon(), "y", 5) }.exceptionOrNull()
        assertThat(second).isInstanceOf(SteppedAsideException::class.java)
        assertThat((System.nanoTime() - startedAt) / 1_000_000).isLessThan(100)
        // Once the stuck call is over, the extension is asked again.
        kotlinx.coroutines.delay(1_800)
        // (it is slow again, so it times out as a failure of the extension, not a step aside)
        assertThat(runCatching { transport.search(addon(), "z", 5) }.exceptionOrNull()).isInstanceOf(com.stash.core.mornye.MornyeException::class.java)
    }
}
