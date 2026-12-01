package com.stash.core.mornye

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** A scripted stand-in for the native library: each method answers from [replies], and every call is recorded. */
class FakeMornyeBackend(override val isAvailable: Boolean = true) : MornyeBackend {
    /** The calls made, as (method, arguments). */
    val calls = CopyOnWriteArrayList<Pair<String, JsonObject>>()

    /** What each method answers (JSON text); a method with no entry answers `{}`. */
    val replies = mutableMapOf<String, (JsonObject) -> String>()

    /** What [readAt] fills in. */
    var bytes: ByteArray = ByteArray(0)

    override fun call(method: String, argsJson: String): String {
        val args = Json.parseToJsonElement(argsJson).jsonObject
        calls += method to args
        return replies[method]?.invoke(args) ?: "{}"
    }

    /** The reads asked, as (token, offset, bufferOffset, length, waitMs). */
    val reads = CopyOnWriteArrayList<List<Any>>()

    override fun readAt(token: String, offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int, waitMs: Int): Int {
        reads += listOf(token, offset, bufferOffset, length, waitMs)
        if (token == "broken") throw IOException("no bytes")
        if (token == "slow") return MornyeBackend.TRY_AGAIN
        if (token == "minus") return -7
        if (offset >= bytes.size) return 0
        val n = minOf(length, bytes.size - offset.toInt())
        bytes.copyInto(buffer, bufferOffset, offset.toInt(), offset.toInt() + n)
        return n
    }

    fun callsTo(method: String) = calls.filter { it.first == method }.map { it.second }
}

/** A reply for `state` listing one installed extension. */
const val STATE_WITH_ONE =
    """{"installed":[{"key":"jio","name":"jio","display_name":"JioSaavn","version":"1.2.0","description":"d",
    "enabled":true,"playable":true,"methods":["searchTracks","download"],"repository":"official","installed_at":5,
    "settings":[],"quality_options":[{"id":"LOSSLESS","kind":"lossless"}],"global_actions":[],
    "access":{"kind":"none","verified":true,"missing":[],"ready":true}}],
    "catalogue":[{"repository":"official","id":"qobuz","version":"2.0.0","display_name":"Qobuz","description":"q",
    "compatible":true,"installed":null,"update":false}],
    "repositories":[{"id":"official","url":"https://example.org/r.json","name":"Mornye","official":true,
    "refreshed_at":null,"error":null,"count":1}]}"""
