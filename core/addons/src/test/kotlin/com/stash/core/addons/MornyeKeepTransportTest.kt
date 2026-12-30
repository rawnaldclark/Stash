package com.stash.core.addons

import com.google.common.truth.Truth.assertThat
import com.stash.addons.contract.StreamRequest
import com.stash.addons.contract.Tier
import com.stash.core.mornye.MornyeBackend
import com.stash.core.mornye.MornyeEngine
import com.stash.core.mornye.MornyeException
import com.stash.core.mornye.MornyeKeeper
import com.stash.core.mornye.MornyePlays
import com.stash.core.mornye.MornyeTrouble
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What the transport asks of the engine to keep a song: the quality option for the tier, lossless only, never a playing job. */
class MornyeKeepTransportTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Backend(private val options: String, private val songFile: File) : MornyeBackend {
        override val isAvailable = true

        /** What the engine says the finished file is. */
        @Volatile var codec = "flac"
        @Volatile var bitDepth = 16
        @Volatile var sampleRate = 44100
        @Volatile var total = 3
        val calls = CopyOnWriteArrayList<Pair<String, kotlinx.serialization.json.JsonObject>>()
        override fun call(method: String, argsJson: String): String {
            val args = Json.parseToJsonElement(argsJson).jsonObject
            calls += method to args
            return when (method) {
                "state" -> """{"installed":[{"key":"jio","name":"jio","display_name":"Jio","version":"1","description":"d",
                    "enabled":true,"playable":true,"methods":["searchTracks","download"],"repository":"official","installed_at":5,
                    "settings":[],"quality_options":$options,"global_actions":[],
                    "access":{"kind":"none","verified":true,"missing":[],"ready":true}}],"catalogue":[],"repositories":[]}"""
                "startDownload", "status" ->
                    """{"token":"job1","key":"jio","id":"t1","stage":"done","playable":true,"finished":true,"done":true,"written":3,"total":$total,
                    "codec":"$codec","bit_depth":$bitDepth,"sample_rate":$sampleRate,"quality":"FLAC_16","file":${Json.encodeToString(kotlinx.serialization.serializer<String>(), songFile.path)}}"""
                else -> "{}"
            }
        }

        override fun readAt(token: String, offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int, waitMs: Int) = 0
        fun started() = calls.filter { it.first == "startDownload" }.map { it.second }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun tearDown() {
        scope.cancel()
    }

    private fun transport(options: String, songFile: File): Pair<EngineMornyeTransport, Backend> {
        val backend = Backend(options, songFile)
        val engine = MornyeEngine(
            backend, File("/store"), tmp.newFolder(), { "ab".repeat(32) }, "1",
            dispatcher = Dispatchers.IO, controlDispatcher = Dispatchers.IO, waitDispatcher = Dispatchers.IO,
        )
        runBlocking { engine.refreshState() }
        return EngineMornyeTransport(engine, MornyePlays(engine, scope), MornyeKeeper(engine, pollMs = 5)) to backend
    }

    private fun addonOf(transport: EngineMornyeTransport): InstalledAddon = InstalledAddon(
        base = "mornye://jio",
        manifest = com.stash.addons.contract.Manifest(
            stash = 1, id = "mornye.jio", name = "Jio", version = "1", kind = com.stash.addons.contract.AddonKind.PHONE,
            resources = listOf("search", "stream"),
        ),
        dialect = AddonDialect.MORNYE,
    )

    private val lossless = """[{"id":"FLAC_24","kind":"lossless","label":"Hi-Res FLAC 24-bit"},{"id":"FLAC_16","kind":"lossless","label":"FLAC 16-bit"},
        {"id":"MP3_320","kind":"lossy","label":"MP3 320"}]"""

    private var songs = 0
    private fun song(): File = tmp.newFile("song${++songs}.flac").apply { writeText("fLaC") }

    @Test fun `the quality asked for is the extension's option for that tier, and the job is not for playing`() = runBlocking<Unit> {
        val (transport, backend) = transport(lossless, song())
        val dest = File(tmp.newFolder(), "k.flac")
        val cd = transport.keep(addonOf(transport), "t1", StreamRequest(Tier.LOSSLESS, Tier.LOSSLESS), dest, KeepLimits()) { _, _ -> }
        assertThat(cd.file.readText()).isEqualTo("fLaC")
        val start = backend.started().single()
        assertThat(start["quality"]!!.jsonPrimitive.content).isEqualTo("FLAC_16")
        assertThat(start["forPlayback"]!!.jsonPrimitive.content).isEqualTo("false")
    }

    @Test fun `hi-res asked for picks the hi-res option`() = runBlocking<Unit> {
        val (transport, backend) = transport(lossless, song())
        transport.keep(addonOf(transport), "t1", StreamRequest(Tier.HIRES, Tier.LOSSLESS), File(tmp.newFolder(), "k.flac"), KeepLimits()) { _, _ -> }
        assertThat(backend.started().single()["quality"]!!.jsonPrimitive.content).isEqualTo("FLAC_24")
    }

    @Test fun `a request that is not lossless, or an extension with no lossless option, starts nothing`() = runBlocking<Unit> {
        val (transport, backend) = transport(lossless, song())
        val lossy = runCatching {
            transport.keep(addonOf(transport), "t1", StreamRequest(Tier.HIGH, Tier.HIGH), File("x.flac"), KeepLimits()) { _, _ -> }
        }.exceptionOrNull()
        assertThat(lossy).isInstanceOf(MornyeKeepRefused::class.java)

        val (lossyOnly, lossyBackend) = transport("""[{"id":"AAC_320","kind":"lossy","label":"AAC 320 kbps"}]""", song())
        val none = runCatching {
            lossyOnly.keep(addonOf(lossyOnly), "t1", StreamRequest(Tier.HIRES, Tier.LOSSLESS), File("x.flac"), KeepLimits()) { _, _ -> }
        }.exceptionOrNull()
        assertThat(none).isInstanceOf(MornyeKeepRefused::class.java)
        assertThat(backend.started()).isEmpty()
        assertThat(lossyBackend.started()).isEmpty()
    }

    private val request = StreamRequest(Tier.HIRES, Tier.LOSSLESS)

    @Test fun `an extension with only ALAC is kept from, and the answer says it is ALAC`() = runBlocking<Unit> {
        val alacOnly = """[{"id":"ALAC_16","kind":"lossless","label":"ALAC 16-bit"}]"""
        val (alac, backend) = transport(alacOnly, song())
        backend.codec = "alac"
        val kept = alac.keep(addonOf(alac), "t1", request, File(tmp.newFolder(), "k.flac"), KeepLimits()) { _, _ -> }
        assertThat(kept.codec).isEqualTo("alac")
        assertThat(backend.started().single()["quality"]!!.jsonPrimitive.content).isEqualTo("ALAC_16")

        // With a FLAC option beside it, the FLAC one is asked for.
        val both = """[{"id":"ALAC_24","kind":"lossless","label":"ALAC 24-bit"},{"id":"FLAC_16","kind":"lossless","label":"FLAC 16-bit"}]"""
        val (mixed, mixedBackend) = transport(both, song())
        mixed.keep(addonOf(mixed), "t1", request, File(tmp.newFolder(), "k.flac"), KeepLimits()) { _, _ -> }
        assertThat(mixedBackend.started().single()["quality"]!!.jsonPrimitive.content).isEqualTo("FLAC_16")
    }

    @Test fun `a file that is not lossless is refused before it is moved, whatever the option was called`() = runBlocking<Unit> {
        val file = song()
        // Apple Music without a supporter's key answers its lossless option with AAC.
        val (transport, backend) = transport("""[{"id":"ALAC_16","kind":"lossless","label":"ALAC 16-bit"}]""", file)
        backend.codec = "aac"
        val thrown = runCatching { transport.keep(addonOf(transport), "t1", request, File(tmp.newFolder(), "k.flac"), KeepLimits()) { _, _ -> } }.exceptionOrNull()
        assertThat(thrown).isInstanceOf(MornyeKeepRefused::class.java)
        assertThat(file.exists()).isTrue()
    }

    @Test fun `a file outside the quality asked for is refused, and one inside it is kept`() = runBlocking<Unit> {
        val cdOnly = StreamRequest(Tier.LOSSLESS, Tier.LOSSLESS)
        val file = song()
        val (transport, backend) = transport(lossless, file)
        backend.bitDepth = 24
        backend.sampleRate = 96000 // hi-res, where only CD was asked for
        val refused = runCatching { transport.keep(addonOf(transport), "t1", cdOnly, File(tmp.newFolder(), "k.flac"), KeepLimits()) { _, _ -> } }.exceptionOrNull()
        assertThat(refused).isInstanceOf(MornyeKeepRefused::class.java)
        assertThat(file.exists()).isTrue()

        val kept = transport.keep(addonOf(transport), "t1", request, File(tmp.newFolder(), "k.flac"), KeepLimits()) { _, _ -> }
        assertThat(kept.bitDepth).isEqualTo(24)
        assertThat(kept.sampleRate).isEqualTo(96000)
    }

    @Test fun `a file bigger than the song can be is refused`() = runBlocking<Unit> {
        val file = song()
        val (transport, backend) = transport(lossless, file)
        backend.total = 500
        val thrown = runCatching {
            transport.keep(addonOf(transport), "t1", request, File(tmp.newFolder(), "k.flac"), KeepLimits(maxBytes = 100)) { _, _ -> }
        }.exceptionOrNull()
        assertThat(thrown).isInstanceOf(MornyeKeepRefused::class.java)
        assertThat(file.exists()).isTrue()
    }
}
