package com.stash.data.download.lossless.addon

import android.util.Log
import com.stash.core.addons.MornyeActionResult
import com.stash.core.addons.MornyeAddons
import com.stash.core.addons.MornyeAction
import com.stash.core.addons.MornyeField
import com.stash.core.addons.MornyeForm
import com.stash.core.mornye.MornyeAccess
import com.stash.core.mornye.MornyeEngine
import com.stash.core.mornye.MornyeException
import com.stash.core.mornye.MornyeLog
import com.stash.core.mornye.MornyeState
import com.stash.data.download.lossless.PlayOrder
import com.stash.data.download.lossless.PlayOrderSwitches
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject

/**
 * What Settings › Add-ons › Mornye extensions asks of the engine (the PC's `MornyeExtensions.svelte`, on the phone): install
 * from a repository or a file, update, remove, switch, the extension's own settings and actions, sign-out, and the
 * repositories. Every call answers with a [Result]: the engine's failure becomes the words to show, never an exception.
 *
 * - **One switch.** An extension has two switches for one thing (the engine's `enabled` and the play order's "off" for
 *   `addon:mornye.<key>`). They are always set together here, so they cannot disagree; an extension the engine has off
 *   stays in the list, so the switch can be flipped back.
 * - **Nothing logged but kinds.** What an extension says (a failure, an action's message) is shown to the person, never
 *   written to a log ([MornyeLog]).
 */
@Singleton
class MornyeManager @Inject constructor(
    private val engine: MornyeEngine,
    private val switches: PlayOrderSwitches,
) {
    /** Mornye is part of this build and its library loaded. */
    val available: Boolean get() = engine.isAvailable

    /** The key that seals extension sign-ins was made again (a backup restore, a new phone): they were reset. */
    val keyWasReplaced: StateFlow<Boolean> get() = engine.keyWasReplaced

    private val resetAcknowledged = kotlinx.coroutines.flow.MutableStateFlow(false)

    /** The person has seen the "sign-ins were reset" notice in this run: it is not shown again until the app restarts. */
    val resetSeen: StateFlow<Boolean> get() = resetAcknowledged

    fun acknowledgeReset() {
        resetAcknowledged.value = true
    }

    sealed interface Result<out T> {
        data class Ok<T>(val value: T) : Result<T>

        /** [message] is for the person; it can hold the extension's own words. */
        data class Failed(val message: String) : Result<Nothing>
    }

    /** One extension's settings: its form and the values saved, what it waits for, and its own actions. */
    data class Panel(
        val fields: List<MornyeField>,
        val values: Map<String, Any?>,
        val actions: List<MornyeAction>,
        val access: MornyeAccess,
    )

    suspend fun read(): Result<MornyeState> = attempt { engine.refreshState() }

    /** Reads the repositories again from the network. */
    suspend fun refresh(): Result<MornyeState> = attempt { engine.refreshRepositories() }

    /** Installs (or updates to) the package [id] of [repository]. A new install is switched on in the play order too. */
    suspend fun install(repository: String, id: String): Result<MornyeState> = attempt {
        val extension = engine.install(repository, id)
        followEngine(extension.key, extension.enabled)
        engine.refreshState()
    }

    /** Installs a package file the person picked; [path] is a copy the engine can read (it is the caller's to delete). */
    suspend fun installFile(path: String): Result<MornyeState> = attempt {
        val extension = engine.installFile(path)
        followEngine(extension.key, extension.enabled)
        engine.refreshState()
    }

    /** Removes the extension; its play-order switch is forgotten, so a later install of it starts switched on. */
    suspend fun remove(key: String): Result<MornyeState> = attempt {
        engine.remove(key)
        runCatching { switches.setOn(PlayOrder.addonKey(MornyeAddons.idOf(key)), true) }
        engine.refreshState()
    }

    /** The one switch: the engine's and the play order's, together. */
    suspend fun setEnabled(key: String, on: Boolean): Result<MornyeState> = attempt {
        engine.setEnabled(key, on)
        followEngine(key, on)
        engine.refreshState()
    }

    suspend fun addRepository(url: String): Result<MornyeState> = attempt {
        engine.addRepository(url.trim())
        engine.refreshState()
    }

    suspend fun removeRepository(id: String): Result<MornyeState> = attempt {
        engine.removeRepository(id)
        engine.refreshState()
    }

    /** The settings form of [key], with the values saved. */
    suspend fun panel(key: String, schema: kotlinx.serialization.json.JsonElement, actions: kotlinx.serialization.json.JsonElement): Result<Panel> = attempt {
        val values = engine.settings(key)
        Panel(MornyeForm.fields(schema), MornyeForm.values(values), MornyeForm.actions(actions), engine.access(key))
    }

    /** Saves the form: [edited] holds only what the person touched. Gives the values as they are saved now. */
    suspend fun save(key: String, fields: List<MornyeField>, edited: Map<String, Any?>): Result<Map<String, Any?>> = attempt {
        val saved = engine.setSettings(key, MornyeForm.toSave(fields, edited))
        MornyeForm.values(saved)
    }

    /** Runs one of the extension's own actions, or submits the form it asked for ([token]). */
    suspend fun runAction(key: String, action: String, input: JsonObject? = null, token: String? = null): Result<MornyeActionResult> = attempt {
        val merged = if (token != null) {
            JsonObject((input?.toMap().orEmpty()) + ("formToken" to kotlinx.serialization.json.JsonPrimitive(token)))
        } else {
            input
        }
        MornyeForm.result(engine.action(key, action, merged))
    }

    suspend fun logout(key: String): Result<MornyeState> = attempt {
        engine.logout(key)
        engine.refreshState()
    }

    /** What the extension waits for now. */
    suspend fun access(key: String): Result<MornyeAccess> = attempt { engine.access(key) }

    private suspend fun followEngine(key: String, on: Boolean) {
        switches.setOn(PlayOrder.addonKey(MornyeAddons.idOf(key)), on)
    }

    private suspend fun <T> attempt(block: suspend () -> T): Result<T> = try {
        Result.Ok(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: MornyeException) {
        Log.w(TAG, "call failed: ${MornyeLog.safe(e.trouble)}")
        Result.Failed(e.trouble.message.trim().take(MAX_WORDS).ifEmpty { "That did not work." })
    } catch (e: java.io.IOException) {
        Log.w(TAG, "call failed: ${e.javaClass.simpleName}")
        Result.Failed("That did not work.")
    }

    private companion object {
        const val TAG = "MornyeManager"
        const val MAX_WORDS = 300
    }
}
