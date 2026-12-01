package com.stash.core.addons

import android.util.Log
import com.stash.addons.contract.AddonKind
import com.stash.addons.contract.Manifest
import com.stash.addons.contract.StreamCapabilities
import com.stash.addons.contract.Tier
import com.stash.core.mornye.MornyeEngine
import com.stash.core.mornye.MornyeException
import com.stash.core.mornye.MornyeExtension
import com.stash.core.mornye.MornyeLog
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * An extra add-on as Settings › Add-ons lists it: its [id] (the play-order key is `addon:<id>`), name and version. Listed
 * whether or not it is switched off, so a switch can always be flipped back.
 */
data class ExtraListing(val id: String, val name: String, val version: String)

/** Add-ons that come from somewhere other than manifests read over HTTP: merged into the registry's list. */
interface ExtraAddons {
    val addons: StateFlow<List<InstalledAddon>>

    /** The same add-ons for the Add-ons screen, switched off ones too. */
    val listed: StateFlow<List<ExtraListing>> get() = NoExtraAddons.listed
}

/** No extra add-ons: for hand-built wiring in tests. */
object NoExtraAddons : ExtraAddons {
    override val addons: StateFlow<List<InstalledAddon>> = MutableStateFlow<List<InstalledAddon>>(emptyList()).asStateFlow()
    override val listed: StateFlow<List<ExtraListing>> = MutableStateFlow<List<ExtraListing>>(emptyList()).asStateFlow()
}

/**
 * Mornye extensions as add-ons (Mornye plan 2026-12-01, PR 3): each extension that is ready becomes an [InstalledAddon] of
 * dialect [AddonDialect.MORNYE], so the play order, its switches, the stream rungs, the look-ahead, Data saver and the
 * health gate all work for it with no routing of its own. Its calls go to the engine in this process ([MornyeTransport]),
 * not over HTTP.
 *
 * *Ready* is: installed, switched on in the engine, able to search and play, signed in or verified when it needs to be
 * ([com.stash.core.mornye.MornyeAccess.ready]), and not switched off in the play order. One that is not ready would only
 * fail, so it is left out; the list follows the engine's [MornyeEngine.installed] as it changes (a verification that
 * completes makes the source appear at once).
 *
 * Where it sits in the order: after Stash's own lossless sources and the other add-ons, as any add-on a user added;
 * the user can drag it.
 */
@Singleton
class MornyeAddons @Inject constructor(
    private val engine: MornyeEngine,
    private val switches: AddonSwitches,
) : ExtraAddons {
    private val state = MutableStateFlow<List<InstalledAddon>>(emptyList())
    override val addons: StateFlow<List<InstalledAddon>> = state.asStateFlow()
    private val listing = MutableStateFlow<List<ExtraListing>>(emptyList())
    override val listed: StateFlow<List<ExtraListing>> = listing.asStateFlow()

    /**
     * Reads what is installed and keeps [addons] current. Does nothing in a build with Mornye off or without its library
     * ([MornyeEngine.isAvailable]): then there are no Mornye add-ons, and nothing in the app ever starts the engine.
     */
    fun start(scope: CoroutineScope) {
        if (!engine.isAvailable) return
        scope.launch(Dispatchers.IO) {
            try {
                engine.refreshState()
            } catch (e: CancellationException) {
                throw e
            } catch (e: MornyeException) {
                Log.w(TAG, "Mornye extensions could not be read: ${MornyeLog.safe(e.trouble)}")
            }
        }
        scope.launch(Dispatchers.Default) {
            combine(engine.installed, switches.defaultsOff) { installed, off -> installed.mapNotNull { toAddon(it, off) } }
                .collect { state.value = it }
        }
        scope.launch(Dispatchers.Default) {
            // Every extension that could be a source (ready), switched off in the play order or not.
            engine.installed.collect { installed ->
                listing.value = installed.mapNotNull { toAddon(it, emptySet()) }
                    .map { ExtraListing(it.id, it.manifest.name, it.manifest.version) }
            }
        }
    }

    companion object {
        private const val TAG = "MornyeAddons"

        /** The id of an extension as an add-on: `mornye.<key>` (`addon:mornye.<key>` in the play order). */
        const val ID_PREFIX = "mornye."

        /** The `base` of an extension's add-on: `mornye://<key>`. The key itself is read back from here. */
        const val BASE_PREFIX = "mornye://"

        fun idOf(key: String): String = ID_PREFIX + key.lowercase().filter { it.isLetterOrDigit() || it == '-' || it == '_' }

        /** The extension's key, from an add-on of ours; null for any other. */
        fun keyOf(addon: InstalledAddon): String? =
            addon.base.takeIf { addon.dialect == AddonDialect.MORNYE && it.startsWith(BASE_PREFIX) }?.removePrefix(BASE_PREFIX)

        /** Whether [id] (an add-on id, or the part after `addon:` in a play-order key) is a Mornye extension's. */
        fun isMornyeId(id: String?): Boolean = id?.startsWith(ID_PREFIX) == true

        /** The tiers an extension's songs come in, from its quality options: lossless when any of them says so. */
        internal fun tiersOf(qualityOptions: JsonElement): List<Tier> =
            if (losslessOf(qualityOptions)) listOf(Tier.LOSSLESS, Tier.HIRES) else listOf(Tier.HIGH)

        /** Whether an extension's quality options name a lossless one (as the PC's stashd reads them). */
        internal fun losslessOf(qualityOptions: JsonElement): Boolean = (qualityOptions as? JsonArray).orEmpty().any { option ->
            val o = option as? JsonObject ?: return@any false
            val words = "${(o["id"] as? JsonPrimitive)?.contentOrNull.orEmpty()} ${(o["kind"] as? JsonPrimitive)?.contentOrNull.orEmpty()}"
                .lowercase()
            "lossless" in words || "flac" in words
        }

        /** The add-on for [extension], or null when it is not ready, is off, or is switched off in the play order. */
        internal fun toAddon(extension: MornyeExtension, off: Set<String>): InstalledAddon? {
            if (!extension.enabled || !extension.playable || !extension.access.ready) return null
            val id = idOf(extension.key)
            if (id in off) return null
            val manifest = Manifest(
                stash = 1,
                id = id,
                name = extension.displayName.ifBlank { extension.name },
                version = extension.version,
                kind = AddonKind.PHONE,
                description = extension.description.ifBlank { null },
                // Search and stream: a song is found by search (matched on the phone) and played as it comes in. Keeping
                // a song (download) comes with PR 4.
                resources = listOf("search", "stream"),
                stream = StreamCapabilities(
                    cors = false,
                    manifests = listOf("none"),
                    tiers = tiersOf(extension.qualityOptions).map { it.wire },
                ),
            )
            return InstalledAddon(
                base = BASE_PREFIX + extension.key,
                manifest = manifest,
                userAdded = true,
                dialect = AddonDialect.MORNYE,
                trust = Trust.UNOFFICIAL,
            )
        }
    }
}
