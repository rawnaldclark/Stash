package com.stash.core.data.weblink.remote

import android.os.SystemClock
import android.util.Log
import com.stash.core.data.weblink.Base64Url
import com.stash.core.data.weblink.mirror.MirrorScheduler
import com.stash.core.data.weblink.SyncCrypto
import com.stash.core.data.weblink.SyncEnvelope
import com.stash.core.data.weblink.SyncJson
import com.stash.core.data.weblink.WebLinkConfig
import com.stash.core.data.weblink.WebLinkRepository
import com.stash.core.data.weblink.handoff.HandoffWireException
import com.stash.core.data.weblink.store.LinkIdentity
import com.stash.core.data.weblink.store.LinkedSpace
import com.stash.core.data.weblink.store.RosterEntry
import com.stash.core.data.weblink.store.WebLinkStore
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * This phone as a remote for a linked browser (spec 2026-10-10 §6.7; sync-v1 §5.7): play, pause, skip, seek and volume, phone →
 * web only in v1.
 *
 * - **When**: one socket on the space (`wss://sync.stashfm.app/v1/spaces/{sid}/ws`), only while the app is in the foreground
 *   ([onForeground] / [onBackground]) and only when the space has a browser at all. The socket is push: a browser that starts
 *   advertising shows up at once, and nothing polls. In the background there is no socket.
 * - **Follows the roster** while in the foreground ([WebLinkStore.rosterVersion]): a browser linked from the in-app scanner
 *   opens the socket then, not at the next foreground (v0.9.123: the card only showed after a restart); one linked while the
 *   socket is open is heard from at once; removing the last one, or unlinking, closes it.
 * - **What it hears**: `ready`/`peer` (which browsers have their socket open), and each browser's `state`, opened under the data
 *   key at `remote:<browser>`, taken only from browsers whose label this phone verified (its roster). A browser that goes quiet for
 *   a minute is treated as gone ([RemoteCards.STALE_MS]).
 * - **What it says**: commands sealed at `remote-cmd:<this phone>:<browser>`, naming the browser's session (`sid`) with an
 *   increasing number, so a command can't be replayed or land in a later session. They go out one at a time in the order they
 *   were tapped, and each session's numbers start at the wall clock in ms, so after the background or a restart (when this phone
 *   has forgotten its numbers) the browser still sees them rise. The card moves at once ([RemoteCards.optimistic]); the browser's
 *   next state confirms it.
 * - **Keys**: `epoch` (a rotation) or an `epoch` / `rotation_due` error lets [WebLinkRepository.refresh] catch up; `4401` (this
 *   phone was removed) lets it find out and forget the link.
 *
 * Remote v2 (spec 2026-11-03 §2.2): a browser can play this phone's queue, driven through the media session
 * (`core:media` `BrowserOutputs` / `WebCastRemote`). For that:
 * - [pin] keeps the socket open while a browser is the output, in the background too: the one exception to "no socket in the
 *   background", with [hold] (this phone the remote for a computer). It lives in the foreground media service, as Listen
 *   Together's room socket does.
 * - [sendTo] names the browser; [send] stays for the card's.
 * - [live] has every live browser's state (with its `caps`), [linked] the space's verified browsers by name.
 * - While pinned, a dropped socket keeps the driven browser's last state, marked [BrowserState.lostAt], and holds what couldn't go
 *   out until that browser is heard from again; the driver decides how long to wait.
 * - The card leaves out the browser this phone drives (the mini player is its remote). A browser still driven by this phone when
 *   it isn't (the playback service died and came back inside the browser's minute) is told to let go, and plays on.
 */
@Singleton
class WebRemote internal constructor(
    private val store: WebLinkStore,
    private val repo: WebLinkRepository,
    private val config: WebLinkConfig,
    private val connector: LiveConnector,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val wallClock: () -> Long,
    private val tickMs: Long,
    /** Told when the socket hears `changed` (another device of the account added to the log): the mirror runs at once. */
    private val mirror: MirrorScheduler? = null,
) : BrowserLink, ComputerLink {
    @Inject constructor(store: WebLinkStore, repo: WebLinkRepository, config: WebLinkConfig, connector: LiveConnector, mirror: MirrorScheduler) :
        this(store, repo, config, connector, CoroutineScope(SupervisorJob() + Dispatchers.IO), { SystemClock.elapsedRealtime() }, System::currentTimeMillis, TICK_MS, mirror)

    private val lock = Mutex()
    /** Taking a number, sealing and sending are one step: commands reach the socket in the order of their numbers. */
    private val sendLock = Mutex()
    private sealed interface Outgoing {
        /** A command and its browser (null: the card's). */
        class Command(val to: String?, val command: RemoteCommand) : Outgoing

        /** [unpin] of pin number [pin], after the commands before it: a session's last release goes out before it closes. */
        class Unpin(val pin: Long) : Outgoing

        /** A command to a linked computer, which keeps its own queue ([ComputerWire]). */
        class ToComputer(val to: String, val command: ComputerCommand) : Outgoing
    }

    /** Taps, in the order they happened (each [send] used to start its own coroutine, which could overtake another). */
    private val outbox = Channel<Outgoing>(Channel.UNLIMITED)
    /**
     * Whether a socket should be open: set by [onForeground] / [onBackground], acted on by one collector with the roster's
     * changes, the latest winning (a background right after a foreground can't leave a socket open behind a slower start).
     * Null: neither yet.
     */
    private val wanted = MutableStateFlow<Boolean?>(null)
    /** The browser this phone's queue plays on ([pin]): the socket stays open for it, foreground or not. */
    private val pinned = MutableStateFlow<String?>(null)
    /** This phone is the remote for a computer ([hold]): the socket stays open, foreground or not. */
    private val computerHeld = MutableStateFlow(false)
    /** How many times [pin] was called (under [pinLock], with [pinned]): an [unpin] is for the pin it followed only. */
    private var pins = 0L
    private val pinLock = Any()
    private var conn: LiveConnection? = null
    /** The space and this phone the open socket said hello for: a different link needs a socket of its own. */
    private var openFor: Pair<String, String>? = null
    private var jobs: List<Job> = emptyList()
    @Volatile private var me = ""
    /** Verified browsers of the space: id → name. Read again on each roster change, so a browser linked later is heard. */
    private val names = MutableStateFlow<Map<String, String>>(emptyMap())
    private val browsers = MutableStateFlow<Map<String, BrowserState>>(emptyMap())
    /** Verified computers of the space (Stash on a computer, type `desktop`): id → name. */
    private val computerNames = MutableStateFlow<Map<String, String>>(emptyMap())
    private val computerStates = MutableStateFlow<Map<String, ComputerLive>>(emptyMap())
    /** The last command number per browser session. */
    private val sent = ConcurrentHashMap<String, Long>()
    /** Browser sessions this phone has told to let go: a state that still names this phone as driver is in flight, not stale. */
    private val released: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    /**
     * Browsers this phone let go of ([release]) and whether they were to pause, until a state no longer names this phone as
     * driver: one that missed the release (a session that changed under it, a socket that was down) is told again, the same.
     */
    private val owed = ConcurrentHashMap<String, Boolean>()

    private val _card = MutableStateFlow<RemoteCard?>(null)

    /** The browser the card shows, or null (none advertises, none is fresh, or the app is in the background). */
    val card: StateFlow<RemoteCard?> = _card.asStateFlow()

    /** Every browser whose socket is open and that has said what it plays, by device id (Remote v2: the "Play on" sheet). */
    override val live: StateFlow<Map<String, BrowserState>> = browsers.asStateFlow()

    /** The space's verified browsers, id → name, open tab or not (read while the socket is wanted). */
    override val linked: StateFlow<Map<String, String>> = names.asStateFlow()

    /** This phone's device id in the space, or null before the socket first opened. */
    override val deviceId: String? get() = me.takeIf { it.isNotEmpty() }

    /** Every linked computer whose socket is open and that has said what it plays, by device id. */
    override val computers: StateFlow<Map<String, ComputerLive>> = computerStates.asStateFlow()

    /** The space's verified computers, id → name, running or not (read while the socket is wanted). */
    override val linkedComputers: StateFlow<Map<String, String>> = computerNames.asStateFlow()

    init {
        scope.launch {
            // In the foreground, each roster change runs start() again: it opens, keeps or closes the socket to match. A pinned
            // browser keeps it open in the background too.
            combine(wanted, pinned, computerHeld, store.rosterVersion) { w, p, h, _ -> Triple(w, p, h) }.collectLatest { (w, p, h) ->
                when {
                    w == true || p != null || h -> start()
                    w == false -> stop()
                    else -> Unit
                }
            }
        }
        scope.launch {
            for (o in outbox) {
                when (o) {
                    is Outgoing.Command -> sendNow(o.to, o.command)
                    is Outgoing.Unpin -> unpinNow(o.pin)
                    is Outgoing.ToComputer -> sendLock.withLock { sendComputerLocked(o.to, o.command) }
                }
            }
        }
    }

    /**
     * [device] plays this phone's queue (Remote v2): the socket stays open until [unpin], in the background too, and a drop
     * keeps that browser's last state for the driver's grace.
     */
    override fun pin(device: String) {
        if (!config.enabled) return
        owed.remove(device)
        browsers.value[device]?.state?.sid?.let(released::remove)
        synchronized(pinLock) {
            pins++
            pinned.value = device
        }
    }

    override fun hold(on: Boolean) {
        if (!config.enabled) return
        computerHeld.value = on
    }

    /**
     * The browser no longer plays this phone's queue: the socket follows the foreground again. Taken in order after the commands
     * sent before it, so the release that ends a session goes out while the socket is still held open for it.
     */
    override fun unpin() {
        outbox.trySend(Outgoing.Unpin(synchronized(pinLock) { pins }))
    }

    /** [unpin], in its turn: nothing changes when a browser was pinned since (the same one picked again included). */
    private fun unpinNow(pin: Long) {
        synchronized(pinLock) {
            if (pin != pins || pinned.value == null) return
            pinned.value = null
        }
        // A lost state kept for the grace is no longer anyone's.
        browsers.update { all -> all.filterValues { it.lostAt == null } }
        publish()
    }

    /**
     * Tells [device] to let go of this phone's queue (`release`), pausing unless [pause] is false. Its states that still name this
     * phone as driver are then in flight, not a reason to tell it again.
     */
    override fun release(device: String, pause: Boolean) {
        owed[device] = pause
        browsers.value[device]?.state?.sid?.let(released::add)
        sendTo(device, RemoteCommand.Release(pause))
    }

    /**
     * The app came to the foreground (ProcessLifecycleOwner ON_START). From here until [onBackground], the socket follows the
     * roster.
     */
    fun onForeground() {
        if (!config.enabled) return
        wanted.value = true
    }

    /** The app went to the background: the socket closes and the card goes. */
    fun onBackground() {
        wanted.value = false
    }

    /**
     * Brings the socket in line with the link (in the foreground, on each roster change): none without a link or a browser in
     * it, one open otherwise. An open socket stays open when only the browsers changed: their names are read again, and a
     * browser no longer in the roster leaves the card. A store that can't be read just now leaves things as they are.
     */
    internal suspend fun start() = lock.withLock {
        val link = try {
            readLink()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "remote: ${e.javaClass.simpleName}")
            return@withLock
        }
        val web = link?.web.orEmpty()
        val desktops = link?.desktops.orEmpty()
        names.value = web.associate { it.deviceId to it.displayName }
        computerNames.value = desktops.associate { it.deviceId to it.displayName }
        // Unlinked, or no browser or computer left: nothing to control, no socket.
        if (link == null || (web.isEmpty() && desktops.isEmpty())) return@withLock close()
        val known = names.value
        if (browsers.value.keys.any { it !in known }) {
            browsers.update { all -> all.filterKeys { it in known } }
            publish()
        }
        computerStates.update { all -> all.filterKeys { it in computerNames.value } }
        val target = link.spaceId to link.deviceId
        if (conn != null && openFor == target) return@withLock
        if (conn != null) close() // linked again, to another space or as another device: that socket's hello is stale
        jobs.forEach { it.cancel() } // a socket that closed for good left its collector and tick behind
        jobs = emptyList()
        me = link.deviceId
        val id = link.identity
        val sp = link.space
        val hello = buildJsonObject {
            put("t", "hello")
            put("device", id.deviceId)
            put("token", Base64Url.encode(id.token))
        }.toString()
        val c = connector.connect("${config.baseUrl}/v1/spaces/${sp.spaceId}/ws", hello, scope)
        conn = c
        openFor = target
        jobs = listOf(
            scope.launch { c.events.collect { onEvent(c, it) } },
            // A frozen tab sends nothing more: the card goes once its last state is a minute old. The card is a foreground
            // thing: in the background (a socket kept open for the browser this phone drives) nothing wakes for it.
            scope.launch {
                while (isActive) {
                    wanted.first { it != false }
                    delay(tickMs)
                    if (wanted.value != false && browsers.value.isNotEmpty()) publish()
                }
            },
        )
    }

    internal suspend fun stop() = lock.withLock { close() }

    /** Closes the socket (if any) and clears the card. Under [lock]. */
    private fun close() {
        conn?.close()
        conn = null
        openFor = null
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        sent.clear()
        released.clear()
        browsers.value = emptyMap()
        computerStates.value = emptyMap()
        publish()
    }

    /** This phone's link and the space's verified browsers, or null when it isn't linked. Throws when the store can't be read now. */
    private suspend fun readLink(): Link? {
        val id = store.identity() ?: return null
        val sp = store.space() ?: return null
        val roster = store.roster()
        return Link(id, sp, roster.filter { it.type == "web" }, roster.filter { it.type == TYPE_DESKTOP })
    }

    private class Link(val identity: LinkIdentity, val space: LinkedSpace, val web: List<RosterEntry>, val desktops: List<RosterEntry>) {
        val deviceId: String get() = identity.deviceId
        val spaceId: String get() = space.spaceId
    }

    /** Sends [command] to the browser on the card (if any) and moves the card at once. Taps go out in the order they happened. */
    fun send(command: RemoteCommand) {
        outbox.trySend(Outgoing.Command(null, command))
    }

    /**
     * Sends [command] to the browser [device] (Remote v2: the one this phone's queue plays on), in order with every other
     * command. One that can't go out now (this phone's socket is down, the browser isn't live) is dropped: the driver says again
     * what a browser missed once it is heard from (sync-v1 §5.7 Driving), so nothing waits here to go out twice.
     */
    override fun sendTo(device: String, command: RemoteCommand) {
        outbox.trySend(Outgoing.Command(device, command))
    }

    /** Sends [command] to the card's browser now. */
    internal suspend fun sendNow(command: RemoteCommand): Boolean = sendNow(null, command)

    internal suspend fun sendNow(to: String?, command: RemoteCommand): Boolean = sendLock.withLock { sendLocked(to, command) }

    /** Seals and sends [command] to [to] (null: the card's browser). Under [sendLock]. */
    private suspend fun sendLocked(to: String?, command: RemoteCommand): Boolean {
        val target = to ?: _card.value?.device ?: return false
        val c = conn
        val b = browsers.value[target]
        if (c == null || b == null || b.lostAt != null) return false
        val env = guard(null) {
            val sp = store.space() ?: return@guard null
            val key = dataKey(sp, sp.epoch) ?: return@guard null
            // Higher than this session's last, and than anything sent before this phone forgot its numbers (background, restart).
            val n = sent.compute(b.state.sid) { _, last -> maxOf((last ?: 0L) + 1, wallClock()) }!!
            SyncCrypto.seal(key, sp.spaceId, sp.epoch, RemoteWire.cmdPlace(me, target), RemoteWire.cmdJson(RemoteCmd(b.state.sid, n, command)))
        } ?: return false
        val frame = buildJsonObject {
            put("t", "cmd")
            put("to", target)
            put("env", SyncJson.encodeToJsonElement(SyncEnvelope.serializer(), env))
        }.toString()
        if (!c.send(frame)) return false
        // The card moves at once. A command to a named browser doesn't touch [live]: that is what the browser said (its driver
        // shows its own commands at once, and judges whether the browser is still there by its states alone).
        if (to == null) {
            browsers.update { all -> all[target]?.let { all + (target to RemoteCards.optimistic(it, command, clock())) } ?: all }
            publish()
        }
        return true
    }

    /**
     * Sends [command] to the computer [device], in order with every other command. One that can't go out now (the socket is
     * down, the computer isn't heard from) is dropped: the remote shows what the computer says, so nothing is left half done.
     */
    override fun sendToComputer(device: String, command: ComputerCommand) {
        outbox.trySend(Outgoing.ToComputer(device, command))
    }

    /** Seals and sends [command] to the computer [to]. Under [sendLock]. */
    private suspend fun sendComputerLocked(to: String, command: ComputerCommand): Boolean {
        val c = conn ?: return false
        val live = computerStates.value[to] ?: return false
        val env = guard(null) {
            val sp = store.space() ?: return@guard null
            val key = dataKey(sp, sp.epoch) ?: return@guard null
            val n = sent.compute(live.state.sid) { _, last -> maxOf((last ?: 0L) + 1, wallClock()) }!!
            SyncCrypto.seal(key, sp.spaceId, sp.epoch, RemoteWire.cmdPlace(me, to), ComputerWire.cmdJson(live.state.sid, n, command))
        } ?: return false
        val frame = buildJsonObject {
            put("t", "cmd")
            put("to", to)
            put("env", SyncJson.encodeToJsonElement(SyncEnvelope.serializer(), env))
        }.toString()
        return c.send(frame)
    }

    // ---------------------------------------------------------------------------------------- frames

    private suspend fun onEvent(c: LiveConnection, e: LiveEvent) {
        if (conn !== c) return
        when (e) {
            LiveEvent.Open -> Unit
            is LiveEvent.Frame -> onFrame(e.text)
            LiveEvent.Dropped -> forgetAll()
            is LiveEvent.Closed -> {
                lock.withLock {
                    if (conn === c) {
                        conn = null
                        openFor = null
                    }
                }
                forgetAll()
                if (e.code == 4401) guard(Unit) { repo.refresh() } // removed: the repository confirms it and forgets the link
            }
        }
    }

    /**
     * This phone's socket went down: every browser is forgotten (its tab may be gone by the time the socket is back), except the
     * one this phone's queue plays on, whose last state stays, marked lost, for the driver's grace.
     */
    private fun forgetAll() {
        val keep = pinned.value
        val now = clock()
        browsers.update { all ->
            val driven = keep?.let(all::get) ?: return@update emptyMap()
            mapOf(driven.device to (if (driven.lostAt == null) driven.copy(lostAt = now) else driven))
        }
        computerStates.value = emptyMap()
        publish()
    }

    private suspend fun onFrame(text: String) {
        val m = try {
            SyncJson.parseToJsonElement(text) as? JsonObject
        } catch (e: IllegalArgumentException) {
            null
        } ?: return
        when (m.str("t")) {
            "ready" -> {
                val live = (m["peers"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.takeIf { p -> p.str("type") == "web" }?.str("device") }.toSet()
                browsers.update { all -> all.filterKeys { it in live } }
                val liveComputers = (m["peers"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonObject)?.takeIf { p -> p.str("type") == TYPE_DESKTOP }?.str("device") }.toSet()
                computerStates.update { all -> all.filterKeys { it in liveComputers } }
                publish()
            }
            "peer" -> if ((m["on"] as? JsonPrimitive)?.booleanOrNull == false) {
                when (m.str("type")) {
                    "web" -> drop(m.str("device"))
                    TYPE_DESKTOP -> m.str("device")?.let { d -> computerStates.update { it - d } }
                }
            }
            "state" -> onState(m.str("from"), m["env"])
            // Another device of the account liked a song, changed a playlist or sent plays: the mirror runs now, so the change
            // shows here within seconds instead of at the next foreground.
            "changed" -> mirror?.live()
            "epoch" -> guard(Unit) { repo.refresh() }
            "error" -> when (m.str("code")) {
                "epoch", "rotation_due" -> guard(Unit) { repo.refresh() }
                "offline" -> {
                    drop(m.str("to"))
                    m.str("to")?.let { d -> computerStates.update { it - d } }
                }
            }
        }
    }

    private suspend fun onState(from: String?, envJson: kotlinx.serialization.json.JsonElement?) {
        from?.let(computerNames.value::get)?.let { return onComputerState(from, it, envJson) }
        val name = from?.let(names.value::get) ?: return // not a browser this phone verified
        val st = guard(null) {
            val env = SyncJson.decodeFromJsonElement(SyncEnvelope.serializer(), envJson ?: return@guard null)
            var sp = store.space() ?: return@guard null
            if (sp.keyFor(env.e) == null && env.e > sp.epoch) {
                repo.refresh() // a rotation this phone hasn't caught up with
                sp = store.space() ?: return@guard null
            }
            val key = dataKey(sp, env.e) ?: return@guard null
            RemoteWire.readState(SyncCrypto.open(key, sp.spaceId, RemoteWire.statePlace(from), env, MAX_PLAIN))
        } ?: return
        // A bye counts only from the session this phone has the newest state of (sync-v1 §5.7): the relay could replay an
        // older one, which must not make an open tab look closed.
        if (st.bye && browsers.value[from]?.let { it.state.sid != st.sid } == true) return
        browsers.update { it + (from to BrowserState(from, name, st, clock())) }
        publish()
        if (from == pinned.value) return
        // A tab saying bye is closing or reloading: nothing sent now would reach it. What it is owed waits for the next tab's
        // state, which is told then if it still names this phone.
        if (st.bye) return
        if (st.driver == null || st.driver != me) {
            owed.remove(from) // it let go
        } else if (released.add(st.sid)) {
            // Still driven by this phone, which no longer drives it. One this phone let go of missed the release: it is told
            // again, the same (paused). Otherwise the playback service stopped and came back inside the browser's minute: it
            // lets go and plays on as its own music (spec 2026-11-03 §2.3 "Resume").
            sendNow(from, RemoteCommand.Release(pause = owed[from] ?: false))
        }
    }

    /** A computer's state: opened like a browser's, read by [ComputerWire]. */
    private suspend fun onComputerState(from: String, name: String, envJson: kotlinx.serialization.json.JsonElement?) {
        val st = guard(null) {
            val env = SyncJson.decodeFromJsonElement(SyncEnvelope.serializer(), envJson ?: return@guard null)
            var sp = store.space() ?: return@guard null
            if (sp.keyFor(env.e) == null && env.e > sp.epoch) {
                repo.refresh()
                sp = store.space() ?: return@guard null
            }
            val key = dataKey(sp, env.e) ?: return@guard null
            ComputerWire.readState(SyncCrypto.open(key, sp.spaceId, RemoteWire.statePlace(from), env, MAX_PLAIN))
        } ?: return
        computerStates.update { it + (from to ComputerLive(from, name, st, clock())) }
    }

    private fun drop(device: String?) {
        if (device == null || device !in browsers.value) return
        browsers.update { it - device }
        publish()
    }

    private fun publish() {
        _card.value = RemoteCards.pick(browsers.value.values, clock(), driven = pinned.value, me = me.takeIf { it.isNotEmpty() })
    }

    private fun dataKey(sp: LinkedSpace, epoch: Int): ByteArray? = sp.keyFor(epoch)?.let { SyncCrypto.dataKey(it, sp.spaceId) }

    /**
     * Every store, crypto and parse step is guarded: a Keystore hiccup, a frame that doesn't open or a newer format must never
     * crash the app from a socket callback; the frame is simply not taken.
     */
    private suspend inline fun <T> guard(fallback: T, crossinline block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: HandoffWireException) {
        Log.w(TAG, "unreadable remote frame: ${e.message}")
        fallback
    } catch (e: Exception) {
        Log.w(TAG, "remote: ${e.javaClass.simpleName}")
        fallback
    }

    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content

    internal companion object {
        private const val TAG = "WebRemote"

        /** A linked computer's device type (Stash on a computer). */
        const val TYPE_DESKTOP = "desktop"

        /** How often the card re-checks freshness while a browser is shown. */
        const val TICK_MS = 5_000L

        /** A state is under 2 KiB of JSON. */
        const val MAX_PLAIN = 64 * 1024
    }
}
