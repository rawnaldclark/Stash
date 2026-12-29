package com.stash.data.download.lossless.addon

import android.content.Context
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
import com.stash.core.mornye.MornyeResetNotice
import com.stash.core.mornye.MornyeState
import com.stash.data.download.lossless.PlayOrder
import com.stash.data.download.lossless.PlayOrderSwitches
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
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
class MornyeManager internal constructor(
    private val engine: MornyeEngine,
    private val switches: PlayOrderSwitches,
    private val notice: ResetNotice,
) {
    @Inject constructor(
        engine: MornyeEngine,
        switches: PlayOrderSwitches,
        @ApplicationContext context: Context,
    ) : this(
        engine, switches,
        object : ResetNotice {
            override fun pending() = MornyeResetNotice.isPending(context)
            override fun clear() = MornyeResetNotice.clear(context)
        },
    )

    /** Whether the person still has to be told that sign-ins were reset; kept across runs until they have seen it. */
    interface ResetNotice {
        fun pending(): Boolean
        fun clear()
    }

    /** Mornye is part of this build and its library loaded. */
    val available: Boolean get() = engine.isAvailable

    private val noticeChanged = MutableStateFlow(0)

    /**
     * The "sign-ins were reset" notice is owed: the key that seals them was made again (in this run or an earlier one) and the
     * person has not yet said OK. Kept across runs, so it is not lost when this screen is not opened in the run it happened.
     */
    val resetNotice: Flow<Boolean> = combine(engine.keyWasReplaced, noticeChanged) { _, _ -> notice.pending() }

    fun acknowledgeReset() {
        notice.clear()
        noticeChanged.value++
    }

    /** The play order's off switches, live: an extension is shown on only when the engine has it on and this does not list it. */
    val playOrderOff: Flow<Set<String>> get() = switches.off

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
        try {
            switches.setOn(PlayOrder.addonKey(MornyeAddons.idOf(key)), true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Forgetting the switch is only tidiness: the extension is gone either way.
        }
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
        val fields = MornyeForm.fields(schema)
        Panel(fields, MornyeForm.values(values, fields), MornyeForm.actions(actions), engine.access(key))
    }

    /** Saves the form: [edited] holds only what the person touched. Gives the values as they are saved now. */
    suspend fun save(key: String, fields: List<MornyeField>, edited: Map<String, Any?>): Result<Map<String, Any?>> {
        // Text typed into a number field that is not a number is said so, never saved as if it were.
        MornyeForm.notANumber(fields, edited)?.let { return Result.Failed("“${it.label}” is not a number.") }
        return attempt {
            val saved = engine.setSettings(key, MornyeForm.toSave(fields, edited))
            MornyeForm.values(saved, fields)
        }
    }

    /** Runs one of the extension's own actions, or submits the form it asked for ([token]). */
    suspend fun runAction(key: String, action: String, input: JsonObject? = null, token: String? = null): Result<MornyeActionResult> = attempt {
        // The follow-up form's token goes beside the input, as the engine reads it; the input is what the person typed.
        MornyeForm.result(engine.action(key, action, input, token))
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
        Result.Failed(MornyeForm.clean(e.trouble.message, MAX_WORDS).ifEmpty { "That did not work." })
    } catch (e: Exception) {
        // Anything else (a disk, a write to the play order) is a failure to show, never a crash; only its kind is logged.
        Log.w(TAG, "call failed: ${e.javaClass.simpleName}")
        Result.Failed("That did not work.")
    }

    companion object {
        private const val TAG = "MornyeManager"
        private const val MAX_WORDS = 300

        /** A kept list older than this is read anew when the page opens. */
        internal const val OLD_MS = 60 * 60_000L

        /**
         * Whether what the repositories offer has to be read before it can be trusted: never read, or read too long ago. An old
         * list names versions that are gone, and each install from it is refused ("Package SHA-256 does not match its
         * repository"), as it was with a list of weeks ago when Mornye 5.6's extensions came out.
         */
        fun listIsOld(state: MornyeState, now: Long = System.currentTimeMillis()): Boolean =
            state.catalogue.isEmpty() || state.repositories.any { now - (it.refreshedAt ?: 0) !in 0..OLD_MS }
    }
}
