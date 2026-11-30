package com.stash.core.data.weblink

import android.util.Log
import com.stash.core.data.weblink.account.AccountCrypto
import com.stash.core.data.weblink.account.AccountKeys
import com.stash.core.data.weblink.account.OwnEnding
import com.stash.core.data.weblink.store.LinkIdentity
import com.stash.core.data.weblink.store.LinkNotes
import com.stash.core.data.weblink.store.LinkedSpace
import com.stash.core.data.weblink.store.RosterEntry
import com.stash.core.data.weblink.store.WebLinkStore
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put

/**
 * The phone's side of a link with Stash on the web, once paired (spec §2.6, §5.2, §12; sync-v1 §3.5, §3.6): the device list
 * (labels opened and keys pinned here), renaming, removing a device (then rotating the key), unlinking everything, walking
 * key envelopes after someone else rotated, and rotating when the server says one is due. Every run holds one lock, so two
 * actions never interleave (spec §7: runs are serialised per device). Pairing itself is [PairingSession].
 */
@Singleton
class WebLinkRepository @Inject constructor(
    private val api: SyncApi,
    private val store: WebLinkStore,
    /** The account's key and state, when the space is an account's ([AccountKeys.None] behaves as before accounts). */
    private val accounts: AccountKeys,
) {
    /** The plain link, with no accounts: every test written before them. */
    constructor(api: SyncApi, store: WebLinkStore) : this(api, store, AccountKeys.None)

    private val lock = Mutex()
    private val _status = MutableStateFlow<WebLinkStatus>(WebLinkStatus.Loading)
    val status: StateFlow<WebLinkStatus> = _status.asStateFlow()

    /**
     * A one-time notice for the screen to show once ("Unlinked from Chrome on Windows.", or in an account's space "You were
     * signed out of your Stash on this phone. …"); null when shown.
     */
    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    fun noticeShown() {
        _notice.value = null
    }

    /**
     * How many of this phone's own endings of its link are running ([endingOwnLink]). A `401 revoked` met meanwhile is that
     * ending seen from another call (a sync that reaches the server between the account's deletion and this phone's own
     * wipe), not another device unlinking this one: it clears the link the same way, but brings no "Unlinked from …" notice.
     */
    private val ownEndings = AtomicInteger(0)

    /**
     * Runs [block], which ends this phone's link itself (an account's "Sign out of this phone" or "Delete account"): any
     * unlink seen while it runs says nothing ([unlinked]); the caller says what happened in its own words. A plain link
     * removed by another device still says "Unlinked from …", as before.
     */
    suspend fun <T> endingOwnLink(block: suspend () -> T): T {
        ownEndings.incrementAndGet()
        try {
            return block()
        } finally {
            ownEndings.decrementAndGet()
        }
    }

    /** Reads the space: device list, labels, keys after a rotation elsewhere, and the rotation a removal left due. */
    suspend fun refresh(): WebLinkResult = guarded { lock.withLock { refreshLocked() } }

    /**
     * Every public action ends in a [WebLinkResult], never an exception: a passing Keystore failure ([LinkStoreUnavailable]) or a
     * provider error keeps the link and reports the problem.
     */
    private suspend fun guarded(block: suspend () -> WebLinkResult): WebLinkResult = try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "link action failed: ${e.javaClass.simpleName}")
        try {
            problem(WebLinkCopy.STORE_BUSY)
        } catch (e2: Exception) {
            WebLinkResult.Failed(WebLinkCopy.STORE_BUSY)
        }
    }

    /**
     * Renames a device. This phone: its label is re-sealed and written (`PUT …/devices/me/label`), so every device sees the new
     * name. Another device: a nickname kept on this phone, since only a device can rewrite its own label.
     *
     * A label sealed under a key a rotation elsewhere has just replaced is of the old epoch, which no device trusts ([openLabel]):
     * the next rotation by another device would remove this phone. The service took a label of any epoch until it checked
     * (`409 epoch`, sync-v1 §3.6), so such a write could replace the good label that rotation sealed. So the space is read and
     * this phone catches up (or rotates, if one is due) before it seals (review I1). A rotation can still land between that
     * read and the write, and one that read the label before the write carries the old name forward: so the space is read
     * again after the write, and when its key moved past the one the label was sealed under, it is sealed again (review C9b).
     */
    suspend fun rename(deviceId: String, name: String): WebLinkResult = guarded { renameLocked(deviceId, name) }

    private suspend fun renameLocked(deviceId: String, name: String): WebLinkResult = lock.withLock {
        val clean = cleanName(name) ?: return@withLock WebLinkResult.Failed("Type a name.")
        val id = store.identity() ?: return@withLock notLinked()
        if (deviceId != id.deviceId) {
            store.saveRoster(store.roster().map { if (it.deviceId == deviceId) it.copy(nickname = clean) else it })
            return@withLock refreshLocked()
        }
        // Caught up first: what is written is under the key the space is on (or nothing, when the link ended or can't settle).
        refreshLocked().let { if (it !is WebLinkResult.Ok) return@withLock it }
        repeat(MAX_ROTATE_TRIES) {
            val sp = store.space() ?: return@withLock notLinked()
            when (val r = api.putMyLabel(auth(id), sp.spaceId, ownLabel(id, sp, clean))) {
                is SyncResult.Ok -> {
                    store.setName(clean)
                    val res = refreshLocked()
                    // Caught up past the key the label was sealed under: sealed again under the new one.
                    if (res !is WebLinkResult.Ok || (store.space()?.epoch ?: sp.epoch) <= sp.epoch) return@withLock res
                }
                is SyncResult.Error -> {
                    if (r.revoked) return@withLock unlinked()
                    // A rotation is due (a device was removed) or happened elsewhere: catch up, then write under the new key.
                    if (r.code != SyncErrorCode.ROTATION_DUE && r.code != SyncErrorCode.EPOCH) return@withLock WebLinkResult.Failed(r.userMessage())
                    val res = refreshLocked()
                    if (res !is WebLinkResult.Ok) return@withLock res
                }
                is SyncResult.Unreachable -> return@withLock WebLinkResult.Failed(WebLinkCopy.OFFLINE)
            }
        }
        WebLinkResult.Failed(WebLinkCopy.UNFINISHED)
    }

    /**
     * Removes a device: cut off at once on the server, then this phone rotates the key so the removed device can't read
     * what comes next (spec §2.6, §5.2). Removing this phone itself is [unlinkEverything]'s job, not this.
     *
     * Only another device's id goes into the request's path: never this phone's, `me` (the service's word for the caller) nor
     * anything that would make another path (review M7). The device is marked removed here before the request goes
     * ([LinkNotes.removed], review M2): until the key moves on its label is still of the current epoch and would verify, so a
     * service that went on listing it would be sealed the next key. A refusal keeps the mark (it never takes one back).
     */
    suspend fun remove(deviceId: String): WebLinkResult = guarded { removeLocked(deviceId) }

    private suspend fun removeLocked(deviceId: String): WebLinkResult = lock.withLock {
        val id = store.identity() ?: return@withLock notLinked()
        val sp = store.space() ?: return@withLock notLinked()
        if (deviceId == id.deviceId || !WebLinkIds.isDeviceId(deviceId)) return@withLock WebLinkResult.Failed(WebLinkCopy.UNFINISHED)
        markRemoved(sp, deviceId)
        when (val r = api.removeDevice(auth(id), sp.spaceId, deviceId)) {
            is SyncResult.Ok -> Unit
            is SyncResult.Error -> when {
                r.revoked -> return@withLock unlinked()
                r.code == SyncErrorCode.NOT_FOUND -> Unit // already gone
                else -> return@withLock WebLinkResult.Failed(r.userMessage())
            }
            is SyncResult.Unreachable -> return@withLock WebLinkResult.Failed(WebLinkCopy.OFFLINE)
        }
        store.saveRoster(store.roster().filter { it.deviceId != deviceId })
        refreshLocked() // the removal left a rotation due: refresh rotates
    }

    /** Unlink everything (spec §2.6): deletes the space on the server; every device is unlinked; no library changes. */
    suspend fun unlinkEverything(): WebLinkResult = guarded { unlinkEverythingLocked() }

    private suspend fun unlinkEverythingLocked(): WebLinkResult = lock.withLock {
        val id = store.identity()
        val sp = store.space()
        if (id == null || sp == null) {
            store.wipe()
            _status.value = WebLinkStatus.NotLinked
            return@withLock WebLinkResult.Ok
        }
        when (val r = api.deleteSpace(auth(id), sp.spaceId)) {
            is SyncResult.Ok -> Unit
            is SyncResult.Error -> if (!r.revoked) return@withLock WebLinkResult.Failed(r.userMessage())
            is SyncResult.Unreachable -> return@withLock WebLinkResult.Failed(WebLinkCopy.OFFLINE)
        }
        store.wipe()
        accounts.forget()
        _status.value = WebLinkStatus.NotLinked
        WebLinkResult.Ok
    }

    /**
     * This phone leaves its space (an account's "Sign out of this phone"): it removes itself on the server, which leaves a
     * rotation due for the devices that stay, then forgets the link here. The library is never touched. Offline it does
     * nothing: a phone that only forgot locally would stay listed, and able to read, until it went idle.
     */
    suspend fun leave(): WebLinkResult = guarded {
        lock.withLock {
            val id = store.identity()
            val sp = store.space()
            if (id != null && sp != null) {
                // Marked before it goes, in this step of the lock: if its answer is lost and the link ends later, that is this
                // sign-out, said as such (review C5). A definite refusal changed nothing: the mark goes back to what it was. An
                // answer that may hide a landed request (none, or a 5xx) keeps it; a later read as a member clears it.
                val before = accounts.ending()
                accounts.markEnding(OwnEnding.SIGN_OUT)
                when (val r = api.removeDevice(auth(id), sp.spaceId, "me")) {
                    is SyncResult.Ok -> Unit
                    is SyncResult.Error -> if (!r.revoked && r.code != SyncErrorCode.NOT_FOUND) {
                        if (r.status in 400..499) accounts.markEnding(before)
                        return@withLock WebLinkResult.Failed(r.userMessage())
                    }
                    is SyncResult.Unreachable -> return@withLock WebLinkResult.Failed(WebLinkCopy.OFFLINE)
                }
            }
            store.wipe()
            accounts.forget()
            _status.value = WebLinkStatus.NotLinked
            WebLinkResult.Ok
        }
    }

    /**
     * The mirror read (or wrote) the space's snapshot sealed under the key of [epoch]: the log before it is gone from the
     * service, and everything after it is sealed under that key or a newer one (sync-v1 §3.5: the previous key is kept
     * "until a snapshot under the new key lands"), so the keys of older epochs go; never the current one. Labels never needed
     * them ([openLabel]). Only for the space [spaceId], if this phone is still in it. Under the link's lock, so it never
     * writes over a key a rotation or a catch-up just saved.
     */
    suspend fun dropKeysBefore(spaceId: String, epoch: Int) {
        try {
            lock.withLock {
                val sp = store.space()?.takeIf { it.spaceId == spaceId } ?: return@withLock
                val next = sp.droppedBefore(epoch)
                if (next.earlierKeys != sp.earlierKeys) store.saveSpace(next)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "old keys kept for now: ${e.javaClass.simpleName}") // the next run tries again
        }
    }

    /** Marks [deviceId] removed here under [sp]'s key, kept before its removal's request goes (review M2). */
    private suspend fun markRemoved(sp: LinkedSpace, deviceId: String) {
        val notes = store.notes() ?: LinkNotes(sp.spaceId)
        val marked = notes.removedAt(sp.epoch)
        if (deviceId !in marked) store.saveNotes(notes.copy(removed = marked + deviceId, removedEpoch = sp.epoch))
    }

    /** The devices removed here while the key is [sp]'s: never sealed to, whatever the service lists (review M2). */
    private suspend fun removedHere(sp: LinkedSpace): Set<String> = store.notes()?.removedAt(sp.epoch).orEmpty()

    /**
     * The key moved on to [epoch]: the devices removed here under an older one are no member's any more (their labels are of an
     * older epoch, which never counts), so their marks go. They count for nothing already ([LinkNotes.removedAt]): a failure
     * here only leaves the file as it was.
     */
    private suspend fun forgetRemoved(epoch: Int) {
        try {
            val notes = store.notes() ?: return
            if (notes.removed.isNotEmpty() && notes.removedEpoch < epoch) store.saveNotes(notes.copy(removed = emptySet(), removedEpoch = 0))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "old removal marks kept for now: ${e.javaClass.simpleName}")
        }
    }

    // -------------------------------------------------------------------------------------------- shared with pairing

    /** Runs [block] under this repository's lock (pairing's final step: join or create, then save). */
    internal suspend fun <T> locked(block: suspend () -> T): T = lock.withLock { block() }

    /** [refresh] for a caller already holding the lock. */
    internal suspend fun refreshLocked(): WebLinkResult {
        val id = store.identity()
        val sp = store.space()
        if (id == null || sp == null) {
            if (id == null) {
                // The device key is definitely gone (a passing failure throws instead): the link is dead. Tell the server
                // while the token still reads, so the browsers don't keep a ghost, then clear it.
                val token = if (sp != null) store.deviceToken() else null
                if (token != null && sp != null) api.removeDevice(DeviceAuth(token.first, token.second), sp.spaceId, "me")
                store.wipe()
                accounts.forget()
            }
            _status.value = WebLinkStatus.NotLinked
            return WebLinkResult.Ok
        }
        var rotated = false
        while (true) {
            val info = when (val r = api.space(auth(id), sp.spaceId)) {
                is SyncResult.Ok -> r.value
                is SyncResult.Error -> return if (r.revoked) unlinked() else problem(r.userMessage())
                is SyncResult.Unreachable -> return problem(WebLinkCopy.OFFLINE)
            }
            // An account's space says so: the account's state follows (who it is, a password changed elsewhere).
            accounts.spaceSeen(sp.spaceId, info.account)
            // This phone's own deletion of the account whose answer was lost: an account route says whether it landed (review M3).
            if (ownEnding() == OwnEnding.DELETE) confirmDelete(id, sp.spaceId)?.let { return it }
            val current = when (val c = catchUp(id, info.epoch)) {
                is CatchUp.Done -> c.space
                is CatchUp.Lost -> return c.result
            }
            val (devices, roster) = verify(id, current, info, store.roster().associateBy { it.deviceId }, removedHere(current))
            store.saveRoster(roster)
            // This phone's own label listed under an older key (a rename by a build before the service checked): sealed again,
            // else the next rotation by another device would remove this phone (review I1). A rotation due seals it anyway.
            if (!info.rotationDue && current.epoch == info.epoch) resealOwnLabel(id, current, info)?.let { return it }
            if (info.rotationDue && !rotated) {
                rotated = true
                when (val r = rotateLocked(id)) {
                    WebLinkResult.Ok -> continue // read the space again under the new key
                    else -> {
                        publish(devices, info, (r as? WebLinkResult.Failed)?.message)
                        return r
                    }
                }
            }
            publish(devices, info, null)
            return WebLinkResult.Ok
        }
    }

    /** This phone's label named [name], sealed under the key of [sp]'s epoch. */
    private fun ownLabel(id: LinkIdentity, sp: LinkedSpace, name: String): SyncEnvelope = SyncCrypto.seal(
        SyncCrypto.dataKey(sp.k, sp.spaceId), sp.spaceId, sp.epoch, SyncCrypto.Place.label(id.deviceId),
        SyncKeys.labelJson(SyncKeys.Label(name, TYPE_PHONE, id.deviceId, id.devicePub)),
    )

    /**
     * Seals this phone's own label again under [sp]'s key when [info] lists it under another epoch (or with none): only a label
     * of the current key counts (sync-v1 §3.6), so another device's next rotation would remove this phone. A repair: a failure
     * other than `revoked` is left for the next read. Null to go on, or the result when the link ended.
     */
    private suspend fun resealOwnLabel(id: LinkIdentity, sp: LinkedSpace, info: SpaceInfo): WebLinkResult? {
        val mine = info.devices.firstOrNull { it.id == id.deviceId } ?: return null
        if (mine.labelCt?.e == sp.epoch) return null
        return when (val r = api.putMyLabel(auth(id), sp.spaceId, ownLabel(id, sp, id.name))) {
            is SyncResult.Error -> if (r.revoked) unlinked() else null
            else -> null
        }
    }

    /**
     * Walks the key envelopes from this phone's epoch up to [serverEpoch], one epoch at a time, each proven under the key
     * before it (sync-v1 §3.5). A missing step or a forged one means this phone links again.
     */
    internal suspend fun catchUp(id: LinkIdentity, serverEpoch: Int): CatchUp {
        var sp = store.space() ?: return CatchUp.Lost(notLinked())
        while (sp.epoch < serverEpoch) {
            val next = sp.epoch + 1
            val env = when (val r = api.key(auth(id), sp.spaceId, next)) {
                is SyncResult.Ok -> r.value.ct
                is SyncResult.Error -> return CatchUp.Lost(
                    when {
                        r.revoked -> unlinked()
                        // No envelope for this phone: it was left out of a rotation. Treated as removed (spec §12).
                        r.code == SyncErrorCode.NO_KEY -> unlinked(selfRemove = true)
                        else -> problem(r.userMessage())
                    },
                )
                is SyncResult.Unreachable -> return CatchUp.Lost(problem(WebLinkCopy.OFFLINE))
            }
            val opened = try {
                SyncKeys.openKeyEnvelope(env, sp.spaceId, id.deviceId, id.devicePriv, id.devicePub, sp.k, sp.epoch)
            } catch (e: SyncCryptoException) {
                Log.w(TAG, "key envelope for epoch $next refused: ${e.message}")
                return CatchUp.Lost(problem(WebLinkCopy.CANT_READ))
            }
            sp = sp.advanced(opened.k, opened.epoch)
            store.saveSpace(sp)
            forgetRemoved(sp.epoch)
        }
        return CatchUp.Done(sp)
    }

    internal sealed interface CatchUp {
        class Done(val space: LinkedSpace) : CatchUp
        class Lost(val result: WebLinkResult) : CatchUp
    }

    /**
     * Opens every member's label (under the current key only: [openLabel]), checks it names that device, and pins its key
     * (sync-v1 §3.6). Returns the list to show and the roster to keep: verified members with their pinned keys; a member
     * whose label carries another key keeps its old pin (and shows "Key changed"); one whose label isn't of the current
     * epoch keeps its old pin and name, unverified, so the next rotation removes it first. One [removed] here under the
     * current key is never verified nor pinned again, whatever its label (review M2).
     */
    internal fun verify(
        id: LinkIdentity,
        sp: LinkedSpace,
        info: SpaceInfo,
        pinned: Map<String, RosterEntry>,
        removed: Set<String> = emptySet(),
    ): Pair<List<LinkedDevice>, List<RosterEntry>> {
        val devices = mutableListOf<LinkedDevice>()
        val roster = mutableListOf<RosterEntry>()
        for (d in info.devices) {
            if (d.id == id.deviceId) {
                devices += LinkedDevice(d.id, d.type, id.name, isMe = true, trust = DeviceTrust.VERIFIED, lastSeenAt = d.lastSeenAt)
                continue
            }
            val known = pinned[d.id]
            val label = if (d.id in removed) null else openLabel(sp, d)
            val trust = when {
                label == null -> DeviceTrust.NOT_VERIFIED
                known != null && !SyncCrypto.sameBytes(known.pub, label.pub) -> DeviceTrust.KEY_CHANGED
                else -> DeviceTrust.VERIFIED
            }
            when {
                trust == DeviceTrust.VERIFIED && label != null ->
                    roster += RosterEntry(d.id, label.type, label.name, known?.pub ?: label.pub, known?.nickname)
                known != null -> roster += known
            }
            val name = known?.nickname?.takeIf { it.isNotBlank() }
                ?: label?.name?.takeIf { trust == DeviceTrust.VERIFIED }
                ?: known?.labelName
                ?: when (d.type) { TYPE_PHONE -> "Phone"; TYPE_DESKTOP -> "Computer"; else -> "Browser" }
            devices += LinkedDevice(d.id, d.type, name, isMe = false, trust = trust, lastSeenAt = d.lastSeenAt)
        }
        return devices to roster
    }

    /**
     * A listed device's label, opened under the current key, or null. Only a label sealed under the current key counts (review
     * C1): every rotation seals each member's label again under the new key, and a join or a rename seals it under the key of
     * the moment, so a member's label is always of the current epoch. One of an older epoch is no member's: a device removed
     * at that rotation still holds that key and could seal it (and the server could list it again). It is never pinned nor
     * sealed to: the next rotation removes its device first.
     */
    private fun openLabel(sp: LinkedSpace, d: SpaceDevice): SyncKeys.Label? {
        val env = d.labelCt?.takeIf { it.e == sp.epoch } ?: return null
        val k = sp.keyFor(env.e) ?: return null
        return try {
            val label = SyncKeys.readLabel(SyncCrypto.open(SyncCrypto.dataKey(k, sp.spaceId), sp.spaceId, SyncCrypto.Place.label(d.id), env), d.id)
            label.takeIf { it.type == d.type }
        } catch (e: SyncCryptoException) {
            null
        }
    }

    /**
     * Rotates the key (spec §5.2, sync-v1 §3.5): first removes every member it can't seal to (no label it opened, a changed
     * key, or one removed here under the current key: [LinkNotes.removed]), then seals a fresh K for the next epoch to each
     * remaining member's pinned key, proven under the current K, re-seals their labels and the mirror config under it, and
     * posts it all in one call. A changed device set is re-read and retried; another device rotating first is caught up with.
     * A listed id that is no device id stops it before any request names one (review M7): only a broken or hostile service
     * lists one, it must go into no path, and a rotation must name every listed device.
     */
    internal suspend fun rotateLocked(id: LinkIdentity): WebLinkResult {
        repeat(MAX_ROTATE_TRIES) {
            val sp0 = store.space() ?: return notLinked()
            val info = when (val r = api.space(auth(id), sp0.spaceId)) {
                is SyncResult.Ok -> r.value
                is SyncResult.Error -> return if (r.revoked) unlinked() else WebLinkResult.Failed(r.userMessage())
                is SyncResult.Unreachable -> return WebLinkResult.Failed(WebLinkCopy.OFFLINE)
            }
            if (info.devices.any { !WebLinkIds.isDeviceId(it.id) }) return WebLinkResult.Failed(WebLinkCopy.SOMETHING_WRONG)
            val sp = when (val c = catchUp(id, info.epoch)) {
                is CatchUp.Done -> c.space
                is CatchUp.Lost -> return c.result
            }
            if (!info.rotationDue) return WebLinkResult.Ok // someone else rotated meanwhile
            // Removed here and still listed: its label is still of the current epoch, so it would verify. Removed again first.
            val (devices, roster) = verify(id, sp, info, store.roster().associateBy { it.deviceId }, removedHere(sp))
            store.saveRoster(roster)
            val unsealable = devices.filter { !it.isMe && it.trust != DeviceTrust.VERIFIED }
            if (unsealable.isNotEmpty()) {
                for (d in unsealable) {
                    when (val r = api.removeDevice(auth(id), sp.spaceId, d.id)) {
                        is SyncResult.Error -> if (r.revoked) return unlinked() else if (r.code != SyncErrorCode.NOT_FOUND) return WebLinkResult.Failed(r.userMessage())
                        is SyncResult.Unreachable -> return WebLinkResult.Failed(WebLinkCopy.OFFLINE)
                        is SyncResult.Ok -> Unit
                    }
                }
                return@repeat // re-read the space without them
            }
            // An account's space: the new key must also be sealed to the account, to the key the space names. A phone that
            // doesn't hold that key (it joined by a code and never signed in, or missed a "sign out everywhere") must not
            // rotate: a rotation the account can't open would lock every later sign-in out. It waits for a device that can.
            val account = info.account
            val accountKey = if (account != null) {
                accounts.keyFor(sp.spaceId, account.keyEpoch) ?: return WebLinkResult.Failed(WebLinkCopy.SIGN_IN_TO_SYNC)
            } else {
                null
            }
            val byId = roster.associateBy { it.deviceId }
            val members = devices.map { it.id }.sorted()
            val next = sp.epoch + 1
            val newK = SyncCrypto.randomBytes(SyncCrypto.KEY_BYTES)
            val newData = SyncCrypto.dataKey(newK, sp.spaceId)
            val deviceEnvelopes = members.associateWith { m ->
                val pub = if (m == id.deviceId) id.devicePub else byId.getValue(m).pub
                SyncKeys.sealKeyFor(newK, sp.spaceId, next, m, pub, members, sp.k)
            }
            val envelopes = if (accountKey != null) {
                deviceEnvelopes + (AccountCrypto.ACCOUNT_ID to AccountCrypto.sealSpaceKey(newK, sp.spaceId, next, members, accountKey))
            } else {
                deviceEnvelopes
            }
            val labels = members.associateWith { m ->
                val label = if (m == id.deviceId) {
                    SyncKeys.Label(id.name, TYPE_PHONE, m, id.devicePub)
                } else {
                    byId.getValue(m).let { SyncKeys.Label(it.labelName, it.type, m, it.pub) }
                }
                SyncCrypto.seal(newData, sp.spaceId, next, SyncCrypto.Place.label(m), SyncKeys.labelJson(label))
            }
            val config = when (val r = api.config(auth(id), sp.spaceId)) {
                is SyncResult.Ok -> r.value?.let { slot ->
                    // Re-sealed as it is (this phone doesn't read mirror settings yet, phase 6). One nobody can open (no key for
                    // its epoch, bad gzip or JSON) mustn't block the rotation: the default (everything off) goes in its place
                    // (sync-v1 §3.5 "No config can block a rotation either").
                    val text = sp.keyFor(slot.env.e)?.let { k ->
                        try {
                            SyncCrypto.open(SyncCrypto.dataKey(k, sp.spaceId), sp.spaceId, SyncCrypto.Place.CONFIG, slot.env)
                                .takeIf { t -> runCatching { SyncJson.parseToJsonElement(t) is kotlinx.serialization.json.JsonObject }.getOrDefault(false) }
                        } catch (e: SyncCryptoException) {
                            null
                        }
                    } ?: defaultConfig(info.serverTime, id.deviceId).also { Log.w(TAG, "config unreadable: the default goes in its place") }
                    SyncCrypto.seal(newData, sp.spaceId, next, SyncCrypto.Place.CONFIG, text)
                }
                is SyncResult.Error -> return if (r.revoked) unlinked() else WebLinkResult.Failed(r.userMessage())
                is SyncResult.Unreachable -> return WebLinkResult.Failed(WebLinkCopy.OFFLINE)
            }
            when (val r = api.rotate(auth(id), sp.spaceId, RotateBody(next, envelopes, labels, config, accountEpoch = account?.keyEpoch))) {
                is SyncResult.Ok -> {
                    store.saveSpace(sp.advanced(newK, next))
                    forgetRemoved(next)
                    Log.i(TAG, "rotated to epoch $next for ${members.size} devices")
                    return WebLinkResult.Ok
                }
                is SyncResult.Error -> when {
                    r.revoked -> return unlinked()
                    // The device set changed, or another device rotated first: read the space again and go on from there.
                    // (or the account took a new key meanwhile: the next read says which, and whether this phone holds it)
                    r.code == SyncErrorCode.DEVICES_CHANGED || r.code == SyncErrorCode.EPOCH || r.code == SyncErrorCode.ACCOUNT_ENVELOPE -> Unit
                    else -> return WebLinkResult.Failed(r.userMessage())
                }
                is SyncResult.Unreachable -> return WebLinkResult.Failed(WebLinkCopy.OFFLINE)
            }
        }
        return WebLinkResult.Failed(WebLinkCopy.UNFINISHED)
    }

    /**
     * Deletes the local link state after a `401 revoked` (or a lost key): the library stays as it is. Says once what happened,
     * unless this phone is ending the link itself right now ([endingOwnLink]): its own sign-out whose answer was lost in its
     * own words ([WebLinkCopy.SIGNED_OUT_HERE]); its own deletion of the account whose answer was lost, only what is sure
     * ([WebLinkCopy.DELETE_UNSURE]: `401 revoked` answers alike for a space that went with its account and a phone another
     * device signed out; only an account route says it was deleted, [confirmDelete]); in an account's space, that it was
     * signed out ([WebLinkCopy.SIGNED_OUT_ELSEWHERE]); a plain link, "Unlinked from …" as before.
     */
    internal suspend fun unlinked(selfRemove: Boolean = false): WebLinkResult {
        val first = store.roster().firstOrNull { it.type == TYPE_WEB }?.displayName ?: "Stash on the web"
        // Asked before the account's state goes with the link: this phone's own ending whose answer was lost (review C5), and
        // whether the link was an account's (then another device's sign-out or deletion ended it: never "Unlinked from" a
        // device that did nothing).
        val own = ownEnding()
        val inAccount = try {
            accounts.inAccount()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        if (selfRemove) {
            val id = store.identity()
            val sp = store.space()
            if (id != null && sp != null) api.removeDevice(auth(id), sp.spaceId, "me") // best effort: free the slot
        }
        store.wipe()
        accounts.forget()
        _status.value = WebLinkStatus.NotLinked
        val notice = when (own) {
            OwnEnding.SIGN_OUT -> WebLinkCopy.SIGNED_OUT_HERE
            OwnEnding.DELETE -> WebLinkCopy.DELETE_UNSURE
            null -> if (inAccount) WebLinkCopy.SIGNED_OUT_ELSEWHERE else WebLinkCopy.unlinkedFrom(first)
        }
        if (ownEndings.get() == 0) _notice.value = notice
        return WebLinkResult.Unlinked(notice)
    }

    /** This phone's own ending whose answer was lost ([AccountKeys.ending]), or null; an unreadable account file reads as none. */
    private suspend fun ownEnding(): OwnEnding? = try {
        accounts.ending()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /**
     * This phone asked to delete its account and heard no answer: the account route (`GET /account`) says whether it landed
     * (sync-v1 §11.5, review M3). A read of the space as a member doesn't: the service deletes the account first and the space
     * second, so one that stopped half way leaves the space answering as before. The account is there: it never landed, and
     * the mark goes. Gone (`no_account`): it landed, at least half way ([accountDeleted]). The link ended: said hedged
     * ([unlinked]). No answer: the mark stays for the next read. Under the lock, after a read of the space. Null to go on.
     */
    private suspend fun confirmDelete(id: LinkIdentity, spaceId: String): WebLinkResult? = when (val r = api.account(auth(id), spaceId)) {
        is SyncResult.Ok -> {
            accounts.markEnding(null)
            null
        }
        is SyncResult.Error -> when {
            r.code == SyncErrorCode.NO_ACCOUNT -> accountDeleted(id, spaceId)
            r.revoked -> unlinked()
            else -> null
        }
        is SyncResult.Unreachable -> null
    }

    /**
     * An account route said the account this phone asked to delete is gone: the deletion landed (perhaps half way, the space
     * left behind). This phone leaves the space, as the deletion would have taken it, forgets the link here and says the
     * account is deleted. The library stays. Under the lock.
     */
    private suspend fun accountDeleted(id: LinkIdentity, spaceId: String): WebLinkResult {
        api.removeDevice(auth(id), spaceId, "me") // best effort: the space goes with its account in any case
        store.wipe()
        accounts.forget()
        _status.value = WebLinkStatus.NotLinked
        if (ownEndings.get() == 0) _notice.value = WebLinkCopy.ACCOUNT_DELETED
        return WebLinkResult.Unlinked(WebLinkCopy.ACCOUNT_DELETED)
    }

    /**
     * After a mirror run, as the web and the computer do (review M3, M5): this phone's own sign-out or deletion whose answer was
     * lost is looked at again with a read of the space under the lock (the run's own read holds no lock, so it can't tell a
     * request that never landed from one still on its way). Nothing when there is none.
     */
    suspend fun settleOwnEnding() {
        if (ownEnding() != null) refresh()
    }

    private fun notLinked(): WebLinkResult {
        _status.value = WebLinkStatus.NotLinked
        return WebLinkResult.Failed("This phone isn't linked.")
    }

    /** A failed refresh: the last list stays, with the problem; with none yet, the devices this phone knows. */
    private suspend fun problem(message: String): WebLinkResult {
        val s = _status.value
        _status.value = if (s is WebLinkStatus.Linked) s.copy(problem = message) else knownDevices(message)
        return WebLinkResult.Failed(message)
    }

    private suspend fun knownDevices(problem: String): WebLinkStatus {
        val id = store.identity() ?: return WebLinkStatus.NotLinked
        val sp = store.space() ?: return WebLinkStatus.NotLinked
        val me = LinkedDevice(id.deviceId, TYPE_PHONE, id.name, isMe = true, trust = DeviceTrust.VERIFIED, lastSeenAt = 0)
        val others = store.roster().map { LinkedDevice(it.deviceId, it.type, it.displayName, isMe = false, trust = DeviceTrust.VERIFIED, lastSeenAt = 0) }
        return WebLinkStatus.Linked(listOf(me) + others, sp.epoch, 0, problem)
    }

    private fun publish(devices: List<LinkedDevice>, info: SpaceInfo, problem: String?) {
        // This phone first, then the others in the order they joined (the server's order).
        _status.value = WebLinkStatus.Linked(devices.sortedByDescending { it.isMe }, info.epoch, info.serverTime, problem, info.account?.name)
    }

    internal companion object {
        const val TAG = "WebLink"
        const val TYPE_PHONE = "phone"
        const val TYPE_WEB = "web"

        /** Stash on a computer: it joins like a browser, and plays with this phone as its remote. */
        const val TYPE_DESKTOP = "desktop"
        const val MAX_ROTATE_TRIES = 4

        fun auth(id: LinkIdentity) = DeviceAuth(id.deviceId, id.token)

        /** `stash-mirror-config` with every kind off, stamped `[wall, 0, <rotator>]` (sync-v1 §3.5, §5.2). */
        fun defaultConfig(wall: Long, deviceId: String): String = kotlinx.serialization.json.buildJsonObject {
            put("kind", "stash-mirror-config")
            put("v", 1)
            put("at", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive(wall)); add(JsonPrimitive(0)); add(JsonPrimitive(deviceId)) })
            put("likes", kotlinx.serialization.json.buildJsonObject { put("dir", "off") })
            put("plays", kotlinx.serialization.json.buildJsonObject { put("dir", "off") })
            put("playlists", kotlinx.serialization.json.buildJsonObject {
                put("dir", "off")
                put("ids", kotlinx.serialization.json.JsonArray(emptyList()))
                put("newOnes", false)
            })
        }.toString()

        /** A label name: trimmed, 1–60 code points (sync-v1 §5.6). */
        fun cleanName(name: String): String? {
            val t = name.trim()
            if (t.isEmpty()) return null
            return t.substring(0, t.offsetByCodePoints(0, minOf(SyncKeys.MAX_LABEL, t.codePointCount(0, t.length))))
        }
    }
}
