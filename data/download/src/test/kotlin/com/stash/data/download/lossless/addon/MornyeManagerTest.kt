package com.stash.data.download.lossless.addon

import com.google.common.truth.Truth.assertThat
import com.stash.core.mornye.MornyeBackend
import com.stash.core.mornye.MornyeEngine
import com.stash.data.download.lossless.PlayOrderSwitches
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

/** The one switch of an extension, and what its settings screen asks of the engine. */
class MornyeManagerTest {
    private class Backend : MornyeBackend {
        override val isAvailable = true
        val calls = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        val replies = mutableMapOf<String, (JsonObject) -> String>()
        override fun call(method: String, argsJson: String): String {
            val args = Json.parseToJsonElement(argsJson).jsonObject
            calls += method to args
            return replies[method]?.invoke(args) ?: "{}"
        }
        override fun readAt(token: String, offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int, waitMs: Int) = 0
    }

    private val state = """{"installed":[{"key":"jio","name":"jio","display_name":"JioSaavn","version":"1.2.0","description":"d",
        "enabled":true,"playable":true,"methods":["searchTracks"],"repository":"official","installed_at":5,"settings":[],
        "quality_options":[],"global_actions":[],"access":{"kind":"none","verified":true,"missing":[],"ready":true}}],
        "catalogue":[],"repositories":[]}"""

    private fun engine(backend: Backend) = MornyeEngine(
        backend, File("/store"), File("/ready"), { "ab".repeat(32) }, "1",
        dispatcher = Dispatchers.IO, controlDispatcher = Dispatchers.IO, waitDispatcher = Dispatchers.IO, searchDispatcher = Dispatchers.IO,
    )

    private class Written(val key: String, val off: Boolean)

    private class Notice(var pending: Boolean = false) : MornyeManager.ResetNotice {
        override fun pending() = pending
        override fun clear() {
            pending = false
        }
    }

    private fun manager(backend: Backend, written: MutableList<Written>, notice: MornyeManager.ResetNotice = Notice()) = MornyeManager(
        engine(backend),
        PlayOrderSwitches(kotlinx.coroutines.flow.flowOf(emptySet())) { key, off -> written += Written(key, off) },
        notice,
    )

    /** What the page reads when one repository was last read at each of [readAt]. */
    private fun listed(vararg readAt: Long?, offered: Boolean = true) = runBlocking {
        val repositories = readAt.mapIndexed { i, at -> """{"id":"r$i","url":"u","name":"n","official":false,"refreshed_at":$at,"error":null,"count":1}""" }
        val catalogue = """{"repository":"r0","id":"tidal","version":"1.2.26","display_name":"Tidal","description":"d","compatible":true,"installed":null,"update":false}"""
        val backend = Backend().apply {
            replies["state"] = { """{"installed":[],"catalogue":[${if (offered) catalogue else ""}],"repositories":[${repositories.joinToString(",")}]}""" }
        }
        (manager(backend, mutableListOf()).read() as MornyeManager.Result.Ok).value
    }

    @Test fun `a list kept for long is read anew before anything is installed from it, a fresh one is not`() {
        val now = 1_798_000_000_000L
        val hour = 60 * 60_000L
        assertThat(MornyeManager.listIsOld(listed(now - 60_000), now)).isFalse()
        assertThat(MornyeManager.listIsOld(listed(now - 27 * 24 * hour), now)).isTrue()
        // One of two is enough, one never read counts, and so does a clock that was set back.
        assertThat(MornyeManager.listIsOld(listed(now, now - 2 * hour), now)).isTrue()
        assertThat(MornyeManager.listIsOld(listed(now, null), now)).isTrue()
        assertThat(MornyeManager.listIsOld(listed(now + 5 * hour), now)).isTrue()
        assertThat(MornyeManager.listIsOld(listed(now, offered = false), now)).isTrue()
    }

    @Test fun `one switch sets the engine and the play order together`() = runBlocking<Unit> {
        val backend = Backend().apply { replies["state"] = { state } }
        val written = mutableListOf<Written>()
        val result = manager(backend, written).setEnabled("jio", false)
        assertThat(result).isInstanceOf(MornyeManager.Result.Ok::class.java)
        val call = backend.calls.first { it.first == "setEnabled" }.second
        assertThat(call["enabled"]!!.jsonPrimitive.content).isEqualTo("false")
        assertThat(written.single().key).isEqualTo("addon:mornye.jio")
        assertThat(written.single().off).isTrue()
    }

    @Test fun `the reset notice stays owed until the person says OK, across runs`() = runBlocking<Unit> {
        val notice = Notice(pending = true)
        val first = manager(Backend(), mutableListOf(), notice)
        assertThat(first.resetNotice.first()).isTrue()
        // A later run (a new manager over the same store) still owes it.
        assertThat(manager(Backend(), mutableListOf(), notice).resetNotice.first()).isTrue()
        first.acknowledgeReset()
        assertThat(first.resetNotice.first()).isFalse()
        assertThat(manager(Backend(), mutableListOf(), notice).resetNotice.first()).isFalse()
    }

    @Test fun `a switch the engine refused leaves the play order alone and says why`() = runBlocking<Unit> {
        val backend = Backend().apply {
            replies["setEnabled"] = { """{"failure":"Mornye could not do that","trouble":"failed"}""" }
            replies["state"] = { state }
        }
        val written = mutableListOf<Written>()
        val result = manager(backend, written).setEnabled("jio", true)
        assertThat(result).isInstanceOf(MornyeManager.Result.Failed::class.java)
        assertThat((result as MornyeManager.Result.Failed).message).isEqualTo("Mornye could not do that")
        assertThat(written).isEmpty()
    }

    @Test fun `removing forgets the play order's off, so a later install starts on`() = runBlocking<Unit> {
        val backend = Backend().apply { replies["state"] = { state } }
        val written = mutableListOf<Written>()
        manager(backend, written).remove("jio")
        assertThat(backend.calls.map { it.first }).contains("remove")
        assertThat(written.single().key).isEqualTo("addon:mornye.jio")
        assertThat(written.single().off).isFalse()
    }

    @Test fun `a new install follows the engine's switch`() = runBlocking<Unit> {
        val extension = Json.parseToJsonElement(state).jsonObject["installed"]!!.let { (it as kotlinx.serialization.json.JsonArray)[0] }
        val backend = Backend().apply {
            replies["install"] = { """{"installed":$extension}""" }
            replies["state"] = { state }
        }
        val written = mutableListOf<Written>()
        manager(backend, written).install("official", "jio")
        assertThat(written.single().off).isFalse()
    }

    @Test fun `saving sends only what was touched, and a failure comes back as words`() = runBlocking<Unit> {
        val backend = Backend().apply {
            replies["setSettings"] = { """{"settings":{"region":"eu"}}""" }
            replies["state"] = { state }
        }
        val fields = com.stash.core.addons.MornyeForm.fields(Json.parseToJsonElement("""[{"key":"region","type":"text"},{"key":"pw","type":"password"}]"""))
        val result = manager(backend, mutableListOf()).save("jio", fields, mapOf("region" to "eu", "pw" to ""))
        assertThat((result as MornyeManager.Result.Ok).value["region"]).isEqualTo("eu")
        val sent = backend.calls.first { it.first == "setSettings" }.second["values"]!!.jsonObject
        assertThat(sent.keys).containsExactly("region")
    }

    @Test fun `an action's form token travels with its answer`() = runBlocking<Unit> {
        val backend = Backend().apply {
            replies["action"] = { """{"result":{"success":true,"message":"ok"}}""" }
            replies["state"] = { state }
        }
        val got = manager(backend, mutableListOf()).runAction("jio", "login", JsonObject(emptyMap()), token = "t9")
        assertThat((got as MornyeManager.Result.Ok).value.message).isEqualTo("ok")
        val args = backend.calls.first { it.first == "action" }.second
        // The token is beside the input, where the engine reads it; the input is only what was typed.
        assertThat(args["token"]!!.jsonPrimitive.content).isEqualTo("t9")
        assertThat(args["input"]!!.jsonObject).doesNotContainKey("formToken")
        assertThat(args["input"]!!.jsonObject).doesNotContainKey("token")
    }

    @Test fun `an action without a form sends no token`() = runBlocking<Unit> {
        val backend = Backend().apply {
            replies["action"] = { """{"result":{"success":true}}""" }
            replies["state"] = { state }
        }
        manager(backend, mutableListOf()).runAction("jio", "clear")
        assertThat(backend.calls.first { it.first == "action" }.second).doesNotContainKey("token")
    }

    @Test fun `text that is not a number is said so and nothing is saved`() = runBlocking<Unit> {
        val backend = Backend().apply { replies["state"] = { state } }
        val fields = com.stash.core.addons.MornyeForm.fields(Json.parseToJsonElement("""[{"key":"port","type":"number","label":"Port"}]"""))
        val result = manager(backend, mutableListOf()).save("jio", fields, mapOf("port" to "abc"))
        assertThat(result).isInstanceOf(MornyeManager.Result.Failed::class.java)
        assertThat((result as MornyeManager.Result.Failed).message).contains("Port")
        assertThat(backend.calls.none { it.first == "setSettings" }).isTrue()
    }

    @Test fun `an emptied number is sent, and the engine answers`() = runBlocking<Unit> {
        val backend = Backend().apply {
            replies["setSettings"] = { """{"settings":{}}""" }
            replies["state"] = { state }
        }
        val fields = com.stash.core.addons.MornyeForm.fields(Json.parseToJsonElement("""[{"key":"port","type":"number"}]"""))
        manager(backend, mutableListOf()).save("jio", fields, mapOf("port" to ""))
        assertThat(backend.calls.first { it.first == "setSettings" }.second["values"]!!.jsonObject.keys).containsExactly("port")
    }

    @Test fun `a saved secret is held as a marker, never as its value`() = runBlocking<Unit> {
        val backend = Backend().apply {
            replies["settings"] = { """{"settings":{"pw":"hunter2","region":"eu"}}""" }
            replies["access"] = { """{"access":{"kind":"none","verified":true,"missing":[],"ready":true}}""" }
            replies["state"] = { state }
        }
        val schema = Json.parseToJsonElement("""[{"key":"pw","type":"password"},{"key":"region","type":"text"}]""")
        val panel = (manager(backend, mutableListOf()).panel("jio", schema, kotlinx.serialization.json.JsonArray(emptyList())) as MornyeManager.Result.Ok).value
        assertThat(panel.values["pw"]).isEqualTo(com.stash.core.addons.MornyeForm.Saved)
        assertThat(panel.values.values.map { it.toString() }).doesNotContain("hunter2")
        assertThat(panel.values["region"]).isEqualTo("eu")
    }
}
