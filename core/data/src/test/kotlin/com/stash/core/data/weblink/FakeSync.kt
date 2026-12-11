package com.stash.core.data.weblink

import com.stash.core.data.weblink.account.AccountCreateBody
import com.stash.core.data.weblink.account.AccountCrypto
import com.stash.core.data.weblink.account.AccountCreated
import com.stash.core.data.weblink.account.AccountDeleteBody
import com.stash.core.data.weblink.account.AccountInfo
import com.stash.core.data.weblink.account.AccountKdf
import com.stash.core.data.weblink.account.AccountLogin
import com.stash.core.data.weblink.account.AccountLoginBody
import com.stash.core.data.weblink.account.AccountPasswordBody
import com.stash.core.data.weblink.account.AccountRecord
import com.stash.core.data.weblink.account.AccountRecoveryBody
import com.stash.core.data.weblink.account.AccountResetBody
import com.stash.core.data.weblink.account.AccountResetDone
import com.stash.core.data.weblink.account.AccountStart
import com.stash.core.data.weblink.account.AccountVault
import com.stash.core.data.weblink.account.NewDevice
import com.stash.core.data.weblink.account.PasswordChanged
import com.stash.core.data.weblink.account.RecordChoice
import com.stash.core.data.weblink.account.RecordSet
import com.stash.core.data.weblink.account.SpaceAccount
import com.stash.core.data.weblink.account.TicketJoinBody
import com.stash.core.data.weblink.store.LinkIdentity
import com.stash.core.data.weblink.store.LinkedSpace
import com.stash.core.data.weblink.store.RosterEntry
import com.stash.core.data.weblink.store.WebLinkStore
import java.security.KeyPair
import java.security.interfaces.ECPublicKey
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A stash-sync Worker in memory, with the rules the phone depends on (MP3APK `infra/sync-worker`): one answer per code, the
 * phone's create/join refused with `409 no_reply` until the browser's reply, tokens checked, `rotationDue` after a removal,
 * `409 devices_changed` and `409 epoch` on rotate, key envelopes per device and epoch. [failNext] makes the next call of a
 * route answer an error instead.
 */
class FakeSyncServer : SyncApi {
    companion object {
        /** The account's place among a space's key envelopes. */
        const val ACCT = "acct"

        /** An account nobody opens for this long is deleted (122 days). */
        const val IDLE_MS = 122L * 86_400_000
    }

    class Slot(val pairId: String, var browser: DeviceRecord) {
        var answer: PairAnswerBody? = null
        var reply: SyncEnvelope? = null
        var burned = false
    }

    class Dev(val id: String, val type: String, val tokenHash: String, val pub: String, var labelCt: SyncEnvelope?, var lastSeenAt: Long = 1_000)

    class Space(val id: String) {
        var epoch = 1
        var rotationDue = false
        val devices = LinkedHashMap<String, Dev>()
        val envelopes = HashMap<Pair<String, Int>, SyncEnvelope>()
        var config: ConfigSlot? = null
        val log = mutableListOf<LogEntry>()
        var head = 0L
        var compactDue = false
        var snapUpto = 0L
        var snapshot: List<SnapshotPartInfo> = emptyList()
        val staged = HashMap<Int, SnapshotPartInfo>()

        /** Playlist covers by id (sync-v1 §12.7): the sealed envelope and when it was stored. */
        val covers = LinkedHashMap<String, Pair<SyncEnvelope, Long>>()

        /** The account this space belongs to (its name), the account key its `acct` envelopes are sealed to, and when the password last changed. */
        var account: String? = null
        var accountKeyEpoch = 1
        var pwChangedAt = 0L
    }

    /** One Stash account, as the Worker's `Account` object keeps it: hashes, sealed vaults, the public key, where its space is. */
    class Account(val name: String, var kdf: AccountKdf, var authHash: String, var vaultPw: AccountVault, var pub: String, val spaceId: String) {
        var recHash: String? = null
        var vaultRc: AccountVault? = null
        var keyEpoch = 1
        var record: AccountRecord? = null
        var createdAt = 0L
        var lastSeenAt = 0L
        var pwChangedAt = 0L

        /** Ticket hash → (the device it is for, used). */
        val tickets = LinkedHashMap<String, Pair<NewDevice, Boolean>>()
    }

    val accounts = HashMap<String, Account>()

    /** Names held after a deletion, and the reserved ones. */
    val heldNames = hashSetOf("stash", "admin", "support")

    /** Wrong tries per name (the Worker counts per name and network: the fake has one network). Five, then `429 wait`. */
    val wrongTries = HashMap<String, Int>()
    var waitSeconds = 60L

    private fun hashOf(proof: String) = SyncCrypto.tokenHash(Base64Url.decode(proof))

    /** The salt answered for a name with no account: stable per name, the shape of a real one. */
    fun fakeSalt(name: String): String = Base64Url.encode(SyncCrypto.sha256("fake|$name".toByteArray()).copyOf(16))

    private fun tryProof(name: String, given: String, stored: String?): SyncResult.Error? {
        if ((wrongTries[name] ?: 0) >= 5) {
            return SyncResult.Error(429, SyncErrorCode.WAIT, "wait", buildJsonObject { put("retryAfter", waitSeconds) }, null)
        }
        if (stored != null && stored == given) {
            wrongTries.remove(name)
            return null
        }
        wrongTries[name] = (wrongTries[name] ?: 0) + 1
        return err(401, SyncErrorCode.DENIED)
    }

    private fun accountOf(auth: DeviceAuth, spaceId: String): Triple<Space, Dev, Account>? {
        val (space, me) = member(auth, spaceId) ?: return null
        val a = space.account?.let { accounts[it] } ?: return null
        return Triple(space, me, a)
    }

    private fun capFor(space: Space, type: String): SyncResult.Error? {
        val phones = space.devices.values.count { it.type == "phone" }
        val others = space.devices.size - phones
        val account = space.account != null
        return when {
            type == "phone" && phones >= (if (account) 3 else 1) -> SyncResult.Error(409, SyncErrorCode.FULL, if (account) "Your account has 3 phones. Remove one first." else "full")
            type != "phone" && others >= (if (account) 7 else 4) -> SyncResult.Error(409, SyncErrorCode.FULL, if (account) "Your account has 7 browsers and computers. Remove one first." else "full")
            else -> null
        }
    }

    override suspend fun accountStart(name: String): SyncResult<AccountStart> {
        calls += "account-start"
        forced("account-start")?.let { return it }
        val a = accounts[name]
        return SyncResult.Ok(AccountStart(a?.kdf ?: AccountKdf(m = 65536, t = 3, p = 1, salt = fakeSalt(name))))
    }

    var lastCreate: AccountCreateBody? = null

    override suspend fun accountCreate(auth: DeviceAuth, body: AccountCreateBody): SyncResult<AccountCreated> {
        calls += "account-create"
        forced("account-create")?.let { return it }
        lastCreate = body
        val make = body.space.create
        val spaceId = make?.id ?: body.space.id ?: return err(400, SyncErrorCode.BAD_REQUEST)
        val authHash = hashOf(body.authKey)
        val existing = accounts[body.name]
        if (existing != null) {
            // The same request again is answered as the first time; anything else is a taken name.
            val same = existing.spaceId == spaceId && existing.pub == body.pub && existing.vaultPw == body.vaultPw && existing.authHash == authHash
            return if (same) SyncResult.Ok(AccountCreated(existing.name, spaceId, spaces.getValue(spaceId).epoch, 1, existing.createdAt, existing.createdAt + IDLE_MS))
            else err(409, SyncErrorCode.TAKEN)
        }
        if (body.name in heldNames) return err(409, SyncErrorCode.TAKEN)
        val space: Space
        if (make != null) {
            val d = make.device
            if (d.id != auth.deviceId || d.tokenHash != SyncCrypto.tokenHash(auth.token)) return err(403, SyncErrorCode.FORBIDDEN)
            if (d.labelCt?.e != 1 || body.envelope.e != 1 || spaces.containsKey(spaceId)) return err(400, SyncErrorCode.BAD_REQUEST)
            space = Space(spaceId)
            space.devices[d.id] = Dev(d.id, d.type, d.tokenHash, d.pub, d.labelCt)
            spaces[spaceId] = space
        } else {
            val (sp, _) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
            if (sp.account != null) return err(409, SyncErrorCode.HAS_ACCOUNT)
            if (sp.rotationDue) return err(409, SyncErrorCode.ROTATION_DUE)
            if (body.envelope.e != sp.epoch) return err(409, SyncErrorCode.EPOCH, buildJsonObject { put("epoch", sp.epoch) })
            space = sp
        }
        val now = ++serverNow
        space.account = body.name
        space.accountKeyEpoch = 1
        space.pwChangedAt = now
        space.envelopes[ACCT to space.epoch] = body.envelope
        accounts[body.name] = Account(body.name, body.kdf, authHash, body.vaultPw, body.pub, spaceId).apply {
            recHash = body.recAuth?.let(::hashOf)
            vaultRc = body.vaultRc
            record = body.record?.let { AccountRecord(it.on, now, it.wording) }
            createdAt = now
            lastSeenAt = now
            pwChangedAt = now
        }
        forcedAfter["account-create"]?.removeFirstOrNull()?.let { return it }
        afterOk("account-create")
        return SyncResult.Ok(AccountCreated(body.name, spaceId, space.epoch, 1, now, now + IDLE_MS))
    }

    /** False: the Worker before sign-ins answered `keyEpoch` and `pwChangedAt` (a device then reads them from the space). */
    var loginSaysKeyEpoch = true

    /** The ticket of the last sign-in, as the device got it (tests that redeem one by hand). */
    var lastTicket: String? = null

    override suspend fun accountLogin(body: AccountLoginBody): SyncResult<AccountLogin> {
        calls += "account-login"
        forced("account-login")?.let { return it }
        val a = accounts[body.name]
        val byCode = body.recAuth != null
        val given = hashOf(body.recAuth ?: body.authKey ?: return err(400, SyncErrorCode.BAD_REQUEST))
        tryProof(body.name, given, a?.let { if (byCode) it.recHash else it.authHash })?.let { return it }
        a!!
        val space = spaces.getValue(a.spaceId)
        // A "sign out everywhere" that reached the account and not the space: no envelope, so no ticket either.
        val envelope = if (space.accountKeyEpoch == a.keyEpoch) space.envelopes[ACCT to space.epoch] else null
        val ticket = Base64Url.encode(SyncCrypto.randomBytes(32))
        if (envelope != null) {
            a.tickets.entries.removeAll { it.value.first.id == body.device.id }
            a.tickets[hashOf(ticket)] = body.device to false
            lastTicket = ticket
        }
        val live = (space.log.map { it.env.e } + space.snapshot.map { it.epoch }).minOrNull()
        val older = if (envelope == null || live == null) emptyList() else (live until space.epoch).mapNotNull { space.envelopes[ACCT to it] }
        return SyncResult.Ok(
            AccountLogin(
                (if (byCode) a.vaultRc else a.vaultPw)!!, envelope, older, space.epoch, a.spaceId, a.pub,
                if (loginSaysKeyEpoch) a.keyEpoch else null, if (loginSaysKeyEpoch) a.pwChangedAt else null,
                if (envelope != null) ticket else null, a.record, a.recHash != null,
            ),
        )
    }

    override suspend fun joinByTicket(auth: DeviceAuth, spaceId: String, body: TicketJoinBody): SyncResult<Joined> {
        calls += "join-ticket"
        forced("join-ticket")?.let { return it }
        val denied = err(401, SyncErrorCode.DENIED)
        val space = spaces[spaceId] ?: return denied
        val a = space.account?.let { accounts[it] } ?: return denied
        val h = hashOf(body.ticket)
        val (device, used) = a.tickets[h] ?: return denied
        if (used || device.id != auth.deviceId || device.tokenHash != SyncCrypto.tokenHash(auth.token) || space.accountKeyEpoch != a.keyEpoch) return denied
        a.tickets[h] = device to true
        if (space.devices.containsKey(device.id)) return err(409, SyncErrorCode.MEMBER)
        if (body.labelCt.e != space.epoch) return err(409, SyncErrorCode.EPOCH, buildJsonObject { put("epoch", space.epoch) })
        capFor(space, device.type)?.let {
            a.tickets[h] = device to false // a full space gives the ticket back
            return it
        }
        space.devices[device.id] = Dev(device.id, device.type, device.tokenHash, device.pub, body.labelCt)
        forcedAfter["join-ticket"]?.removeFirstOrNull()?.let { return it }
        afterOk("join-ticket")
        return SyncResult.Ok(Joined(device.id, device.type, space.epoch))
    }

    override suspend fun account(auth: DeviceAuth, spaceId: String): SyncResult<AccountInfo> {
        calls += "account"
        forced("account")?.let { return it }
        val (space, _) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        val a = space.account?.let { accounts[it] } ?: return err(404, SyncErrorCode.NO_ACCOUNT)
        return SyncResult.Ok(
            AccountInfo(
                a.name, a.createdAt, a.lastSeenAt + IDLE_MS, a.record, a.recHash != null, a.keyEpoch, a.pwChangedAt, spaceId,
                space.devices.values.map { SpaceDevice(it.id, it.type, it.pub, it.labelCt, 1_000, it.lastSeenAt) },
            ),
        )
    }

    private fun noAccount(auth: DeviceAuth, spaceId: String): SyncResult.Error =
        if (member(auth, spaceId) == null) err(401, SyncErrorCode.REVOKED) else err(404, SyncErrorCode.NO_ACCOUNT)

    override suspend fun accountPassword(auth: DeviceAuth, spaceId: String, body: AccountPasswordBody): SyncResult<PasswordChanged> {
        calls += "account-password"
        forced("account-password")?.let { return it }
        val (space, _, a) = accountOf(auth, spaceId) ?: return noAccount(auth, spaceId)
        if (a.recHash != null && body.kdf.salt != a.kdf.salt) return err(409, SyncErrorCode.SALT)
        a.kdf = body.kdf
        a.authHash = hashOf(body.authKey)
        a.vaultPw = body.vaultPw
        a.pwChangedAt = ++serverNow
        a.tickets.clear()
        space.pwChangedAt = a.pwChangedAt
        return SyncResult.Ok(PasswordChanged(a.pwChangedAt))
    }

    override suspend fun accountRecovery(auth: DeviceAuth, spaceId: String, body: AccountRecoveryBody): SyncResult<Unit> {
        calls += "account-recovery"
        forced("account-recovery")?.let { return it }
        val (_, _, a) = accountOf(auth, spaceId) ?: return noAccount(auth, spaceId)
        a.recHash = hashOf(body.recAuth)
        a.vaultRc = body.vaultRc
        return SyncResult.Ok(Unit)
    }

    /** The last "sign out everywhere" sent, answered or not. */
    var lastReset: AccountResetBody? = null

    override suspend fun accountReset(auth: DeviceAuth, spaceId: String, body: AccountResetBody): SyncResult<AccountResetDone> {
        calls += "account-reset"
        lastReset = body
        forced("account-reset")?.let { return it }
        val (space, me, a) = accountOf(auth, spaceId) ?: return noAccount(auth, spaceId)
        if (body.keep != me.id) return err(400, SyncErrorCode.BAD_REQUEST)
        if (body.envelope.e != space.epoch) return err(409, SyncErrorCode.EPOCH, buildJsonObject { put("epoch", space.epoch) })
        a.pub = body.pub
        a.kdf = body.kdf
        a.authHash = hashOf(body.authKey)
        a.vaultPw = body.vaultPw
        a.recHash = body.recAuth?.let(::hashOf)
        a.vaultRc = body.vaultRc
        a.keyEpoch++
        a.pwChangedAt = ++serverNow
        a.tickets.clear()
        val removed = space.devices.keys.filter { it != me.id }
        removed.forEach { space.devices.remove(it) }
        space.envelopes.keys.removeAll { it.first == ACCT }
        space.envelopes[ACCT to space.epoch] = body.envelope
        space.accountKeyEpoch = a.keyEpoch
        space.pwChangedAt = a.pwChangedAt
        space.rotationDue = true
        forcedAfter["account-reset"]?.removeFirstOrNull()?.let { return it }
        afterOk("account-reset")
        return SyncResult.Ok(AccountResetDone(a.keyEpoch, removed.size, a.pwChangedAt))
    }

    /**
     * "Sign out everywhere" whose account half landed and whose space half didn't (the Worker's second call failed): the
     * account has the new key pair and epoch, the space still names the old one and keeps every device.
     */
    fun resetAccountHalfOnly(name: String, pub: String = Base64Url.encode(AccountCrypto.newAccountKey().pub)) {
        val a = accounts.getValue(name)
        a.pub = pub
        a.keyEpoch++
        a.recHash = null
        a.vaultRc = null
        a.tickets.clear()
    }

    override suspend fun accountRecord(auth: DeviceAuth, spaceId: String, body: RecordChoice): SyncResult<RecordSet> {
        calls += "account-record"
        forced("account-record")?.let { return it }
        val (_, _, a) = accountOf(auth, spaceId) ?: return noAccount(auth, spaceId)
        val record = AccountRecord(body.on, ++serverNow, body.wording)
        a.record = record
        return SyncResult.Ok(RecordSet(record))
    }

    override suspend fun accountDelete(auth: DeviceAuth, spaceId: String, body: AccountDeleteBody): SyncResult<Unit> {
        calls += "account-delete"
        forced("account-delete")?.let { return it }
        val (_, _, a) = accountOf(auth, spaceId) ?: return noAccount(auth, spaceId)
        tryProof(a.name, hashOf(body.authKey), a.authHash)?.let { return it }
        accounts.remove(a.name)
        heldNames += a.name
        spaces.remove(spaceId)
        return SyncResult.Ok(Unit)
    }

    /** The server's clock for log rows and the config slot (advances by one per write). */
    var serverNow = 1_000_000L

    /** When set: that many more log posts land, then every post is unreachable (a run cut short mid-push). */
    var failPostsAfter: Int? = null

    /** Log batches before `409 compact` (the Worker's is 2,000). */
    var logLimit = 2_000

    val slots = HashMap<String, Slot>()
    val spaces = HashMap<String, Space>()
    val calls = mutableListOf<String>()

    /** Called once the phone has answered a code (the browser's turn: it may reply, or sponsor and reply). */
    var onAnswered: (Slot) -> Unit = {}

    /** How many `204 pending` the reply long-poll gives before it looks at the slot. */
    var pendingPolls = 0

    private val forced = HashMap<String, ArrayDeque<SyncResult.Error>>()

    fun failNext(route: String, error: SyncResult.Error) {
        forced.getOrPut(route) { ArrayDeque() }.addLast(error)
    }

    private fun forced(route: String): SyncResult.Error? = forced[route]?.removeFirstOrNull()

    /**
     * The next call to [route] does its work, then answers [result]: an error (the Worker failed after committing) or
     * [SyncResult.Unreachable] (the answer was lost on the way back). Routes: `account-create`, `account-reset`, `join-ticket`.
     */
    fun failAfterNext(route: String, result: SyncResult<Nothing>) {
        forcedAfter.getOrPut(route) { ArrayDeque() }.addLast(result)
    }

    private val forcedAfter = HashMap<String, ArrayDeque<SyncResult<Nothing>>>()

    /**
     * Called with the route right before `account-create`, `account-reset` or `join-ticket` answers yes, its work done: a
     * test cancels the caller there, between the server's yes and the phone's own write.
     */
    var afterOk: (String) -> Unit = {}

    private fun err(status: Int, code: String, body: JsonObject? = null) = SyncResult.Error(status, code, code, body)

    private fun member(auth: DeviceAuth, spaceId: String): Pair<Space, Dev>? {
        val s = spaces[spaceId] ?: return null
        val d = s.devices[auth.deviceId] ?: return null
        return if (d.tokenHash == SyncCrypto.tokenHash(auth.token)) s to d else null
    }

    // ------------------------------------------------------------------------------------------ the browser's side

    fun openSlot(pairId: String, browser: DeviceRecord) {
        slots[pairId] = Slot(pairId, browser)
    }

    fun postReply(pairId: String, ct: SyncEnvelope) {
        slots.getValue(pairId).reply = ct
    }

    /** The browser as sponsor (it holds a phone-less space): adds the phone from its answer, before replying. */
    fun browserAddsPhone(spaceId: String, pairId: String, labelCt: SyncEnvelope) {
        val slot = slots.getValue(pairId)
        val phone = slot.answer!!.device
        spaces.getValue(spaceId).devices[phone.id] = Dev(phone.id, "phone", phone.tokenHash, phone.pub, labelCt)
        slot.burned = true
    }

    // ------------------------------------------------------------------------------------------ SyncApi

    override suspend fun pairLabel(pairId: String): SyncResult<PairLabelInfo> {
        calls += "label"
        forced("label")?.let { return it }
        val s = slots[pairId] ?: return err(410, SyncErrorCode.EXPIRED)
        if (s.answer != null) return err(409, SyncErrorCode.USED)
        return SyncResult.Ok(PairLabelInfo(s.browser.labelCt, 180_000, DeviceRef(s.browser.id, s.browser.pub)))
    }

    override suspend fun pairAnswer(pairId: String, body: PairAnswerBody): SyncResult<Unit> {
        calls += "answer"
        forced("answer")?.let { return it }
        val s = slots[pairId] ?: return err(410, SyncErrorCode.EXPIRED)
        if (s.answer != null) return err(409, SyncErrorCode.USED)
        s.answer = body
        onAnswered(s)
        return SyncResult.Ok(Unit)
    }

    override suspend fun pairReply(pairId: String, auth: DeviceAuth): SyncResult<PairReplyInfo?> {
        calls += "reply"
        forced("reply")?.let { return it }
        val s = slots[pairId] ?: return err(410, SyncErrorCode.EXPIRED)
        if (s.answer?.device?.tokenHash != SyncCrypto.tokenHash(auth.token)) return err(401, SyncErrorCode.UNAUTHORIZED)
        if (pendingPolls > 0) {
            pendingPolls--
            return SyncResult.Ok(null)
        }
        return SyncResult.Ok(s.reply?.let(::PairReplyInfo))
    }

    override suspend fun createSpace(auth: DeviceAuth, body: CreateSpaceBody): SyncResult<SpaceCreated> {
        calls += "create"
        forced("create")?.let { return it }
        val slot = slots[body.pairId] ?: return err(410, SyncErrorCode.EXPIRED)
        val phone = slot.answer?.device ?: return err(409, "pending")
        if (phone.id != auth.deviceId || phone.tokenHash != SyncCrypto.tokenHash(auth.token)) return err(403, SyncErrorCode.FORBIDDEN)
        if (slot.reply == null) return err(409, SyncErrorCode.NO_REPLY)
        if (slot.burned) return err(409, SyncErrorCode.USED)
        if (spaces.containsKey(body.spaceId)) return err(409, SyncErrorCode.EXISTS)
        val space = Space(body.spaceId)
        space.devices[phone.id] = Dev(phone.id, "phone", phone.tokenHash, phone.pub, body.labels[phone.id])
        val b = slot.browser
        space.devices[b.id] = Dev(b.id, "web", b.tokenHash, b.pub, body.labels[b.id])
        spaces[body.spaceId] = space
        slot.burned = true
        forcedAfter["create"]?.removeFirstOrNull()?.let { return it }
        return SyncResult.Ok(SpaceCreated(body.spaceId, 1))
    }

    override suspend fun join(auth: DeviceAuth, spaceId: String, body: JoinBody): SyncResult<Joined> {
        calls += "join"
        forced("join")?.let { return it }
        val (space, me) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        val slot = slots[body.pairId] ?: return err(410, SyncErrorCode.EXPIRED)
        if (body.epoch != space.epoch && body.envelope?.e != space.epoch) {
            return err(409, SyncErrorCode.EPOCH, buildJsonObject { put("epoch", space.epoch) })
        }
        if (body.labelCt.e != space.epoch) return err(409, SyncErrorCode.EPOCH, buildJsonObject { put("epoch", space.epoch) })
        if (me.type == "phone" && slot.reply == null) return err(409, SyncErrorCode.NO_REPLY)
        if (slot.burned) return err(409, SyncErrorCode.USED)
        val add = slot.browser
        if (space.devices.containsKey(add.id)) return err(409, SyncErrorCode.MEMBER)
        capFor(space, "web")?.let { return it }
        space.devices[add.id] = Dev(add.id, "web", add.tokenHash, add.pub, body.labelCt)
        body.envelope?.let { space.envelopes[add.id to space.epoch] = it }
        slot.burned = true
        return SyncResult.Ok(Joined(add.id, "web", space.epoch))
    }

    override suspend fun space(auth: DeviceAuth, spaceId: String): SyncResult<SpaceInfo> {
        calls += "space"
        forced("space")?.let { return it }
        val (space, me) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        return SyncResult.Ok(
            SpaceInfo(
                spaceId = space.id,
                me = me.id,
                epoch = space.epoch,
                rotationDue = space.rotationDue,
                devices = space.devices.values.map { SpaceDevice(it.id, it.type, it.pub, it.labelCt, 1_000, it.lastSeenAt) },
                serverTime = serverNow,
                head = space.head,
                compactDue = space.compactDue,
                snapshot = space.snapshot.firstOrNull()?.let { SnapshotMeta(it.uptoSeq, it.count, it.epoch) },
                account = space.account?.let { SpaceAccount(it, space.accountKeyEpoch, space.pwChangedAt) },
            ),
        )
    }

    /**
     * As the deployed Worker (`space.js` `setLabel`): `PUT …/devices/me/label` takes a label of any epoch. By default this
     * fake answers one of another epoch `409 epoch`.
     */
    var labelAnyEpoch = false

    /** Called with each label the service took (`PUT …/devices/me/label`), in order. */
    var afterLabel: (SyncEnvelope) -> Unit = {}

    override suspend fun putMyLabel(auth: DeviceAuth, spaceId: String, labelCt: SyncEnvelope): SyncResult<Unit> {
        calls += "label-put"
        forced("label-put")?.let { return it }
        val (space, me) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        if (space.rotationDue) return err(409, SyncErrorCode.ROTATION_DUE)
        if (!labelAnyEpoch && labelCt.e != space.epoch) return err(409, SyncErrorCode.EPOCH, buildJsonObject { put("epoch", space.epoch) })
        me.labelCt = labelCt
        afterLabel(labelCt)
        return SyncResult.Ok(Unit)
    }

    override suspend fun removeDevice(auth: DeviceAuth, spaceId: String, deviceId: String): SyncResult<Unit> {
        calls += "remove:$deviceId"
        forced("remove")?.let { return it }
        val (space, me) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        val id = if (deviceId == "me") me.id else deviceId
        space.devices.remove(id) ?: return err(404, SyncErrorCode.NOT_FOUND)
        if (space.devices.isEmpty() && space.account == null) spaces.remove(spaceId) else space.rotationDue = true
        return SyncResult.Ok(Unit)
    }

    override suspend fun deleteSpace(auth: DeviceAuth, spaceId: String): SyncResult<Unit> {
        calls += "delete-space"
        val (space, _) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        if (space.account != null) return err(409, SyncErrorCode.ACCOUNT)
        spaces.remove(spaceId)
        return SyncResult.Ok(Unit)
    }

    override suspend fun key(auth: DeviceAuth, spaceId: String, epoch: Int): SyncResult<KeyEnvelopeInfo> {
        calls += "key:$epoch"
        val (space, me) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        val env = space.envelopes[me.id to epoch] ?: return err(404, SyncErrorCode.NO_KEY)
        return SyncResult.Ok(KeyEnvelopeInfo(epoch, env))
    }

    var lastRotate: RotateBody? = null

    override suspend fun rotate(auth: DeviceAuth, spaceId: String, body: RotateBody): SyncResult<Rotated> {
        calls += "rotate"
        forced("rotate")?.let { return it }
        val (space, _) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        if (body.epoch != space.epoch + 1) return err(409, SyncErrorCode.EPOCH, buildJsonObject { put("epoch", space.epoch) })
        val acct = space.account != null
        val accountBody = buildJsonObject {
            put("epoch", space.epoch)
            if (acct) put("account", buildJsonObject { put("keyEpoch", space.accountKeyEpoch) })
        }
        if (body.envelopes.keys - ACCT != space.devices.keys) return err(409, SyncErrorCode.DEVICES_CHANGED, accountBody)
        if (acct && (ACCT !in body.envelopes || body.accountEpoch != space.accountKeyEpoch)) return err(409, SyncErrorCode.ACCOUNT_ENVELOPE, accountBody)
        if (!acct && ACCT in body.envelopes) return err(409, SyncErrorCode.DEVICES_CHANGED, accountBody)
        if (space.config != null && body.config == null) return err(400, SyncErrorCode.BAD_REQUEST)
        lastRotate = body
        space.epoch = body.epoch
        space.rotationDue = false
        body.envelopes.forEach { (id, env) -> space.envelopes[id to body.epoch] = env }
        body.labels?.forEach { (id, env) -> space.devices[id]?.labelCt = env }
        body.config?.let { space.config = ConfigSlot("", ++serverNow, it) }
        if (space.log.isNotEmpty() || space.snapshot.isNotEmpty()) space.compactDue = true
        return SyncResult.Ok(Rotated(body.epoch))
    }

    override suspend fun config(auth: DeviceAuth, spaceId: String): SyncResult<ConfigSlot?> {
        calls += "config"
        val (space, _) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        return SyncResult.Ok(space.config)
    }

    override suspend fun putConfig(auth: DeviceAuth, spaceId: String, env: SyncEnvelope, ifMatch: Long): SyncResult<SlotWritten> {
        calls += "putConfig"
        forced("putConfig")?.let { return it }
        val (space, me) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        if (space.rotationDue) return err(409, SyncErrorCode.ROTATION_DUE)
        if (env.e != space.epoch) return err(409, SyncErrorCode.EPOCH)
        if ((space.config?.serverAt ?: 0L) != ifMatch) return err(412, SyncErrorCode.CHANGED)
        space.config = ConfigSlot(me.id, ++serverNow, env)
        return SyncResult.Ok(SlotWritten(serverNow))
    }

    /** How many entries one log page holds (the Worker's is larger; a test makes pages of one). */
    var logPage = 200

    /** A read of the log after this position answers 503 (the page never comes). */
    var failLogAfter: Long? = null

    override suspend fun logAfter(auth: DeviceAuth, spaceId: String, seq: Long): SyncResult<LogPage> {
        calls += "logAfter:$seq"
        forced("logAfter")?.let { return it }
        if (seq == failLogAfter) return err(503, SyncErrorCode.UNAVAILABLE)
        val (space, _) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        if (seq < space.snapUpto) return err(409, SyncErrorCode.SNAPSHOT)
        val after = space.log.filter { it.seq > seq }
        return SyncResult.Ok(LogPage(after.take(logPage), space.head, after.size > logPage))
    }

    /** Runs once before the next post, by anyone: another device's batch landing between a device's pull and its push. */
    var beforeNextPost: (suspend () -> Unit)? = null

    override suspend fun postLog(auth: DeviceAuth, spaceId: String, env: SyncEnvelope): SyncResult<LogPosted> {
        beforeNextPost?.let {
            beforeNextPost = null
            it()
        }
        calls += "postLog"
        forced("postLog")?.let { return it }
        failPostsAfter?.let { n -> if (n <= 0) return SyncResult.Unreachable("offline") else failPostsAfter = n - 1 }
        val (space, me) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        if (space.rotationDue) return err(409, SyncErrorCode.ROTATION_DUE)
        if (env.e != space.epoch) return err(409, SyncErrorCode.EPOCH)
        if (space.compactDue || space.head - space.snapUpto >= logLimit) return err(409, SyncErrorCode.COMPACT)
        val e = LogEntry(++space.head, me.id, ++serverNow, env)
        space.log += e
        if (loseNextPostAnswer) {
            loseNextPostAnswer = false
            return SyncResult.Unreachable("answer lost")
        }
        return SyncResult.Ok(LogPosted(e.seq, e.serverAt))
    }

    override suspend fun putSnapshot(auth: DeviceAuth, spaceId: String, uptoSeq: Long, part: Int, count: Int, env: SyncEnvelope): SyncResult<SnapshotPut> {
        calls += "putSnapshot:$uptoSeq:$part/$count"
        forced("putSnapshot")?.let { return it }
        // Another device took the staging over: every part of this upload is answered `complete: false`, nothing replaced.
        if (snapshotTakenOver) return SyncResult.Ok(SnapshotPut(false))
        val (space, _) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        if (space.rotationDue) return err(409, SyncErrorCode.ROTATION_DUE)
        if (env.e != space.epoch) return err(409, SyncErrorCode.EPOCH)
        if (uptoSeq > space.head || uptoSeq < space.snapUpto) return err(409, SyncErrorCode.STALE)
        if (space.compactDue && uptoSeq != space.head) return err(409, SyncErrorCode.STALE)
        if (space.staged.values.any { it.uptoSeq != uptoSeq || it.count != count }) space.staged.clear()
        space.staged[part] = SnapshotPartInfo(uptoSeq, part, count, env.e, env)
        if (space.staged.size < count) return SyncResult.Ok(SnapshotPut(false))
        space.snapshot = (0 until count).map { space.staged.getValue(it) }
        space.staged.clear()
        space.log.removeAll { it.seq <= uptoSeq }
        space.snapUpto = uptoSeq
        space.compactDue = false
        return SyncResult.Ok(SnapshotPut(true))
    }

    // ------------------------------------------------------------------------------------------ playlist covers (sync-v1 §12.7)

    /** A service from before covers: every cover route answers `404`. */
    var noCoverRoutes = false

    /** The totals answer carries no `count`/`bytes`. */
    var coverListBare = false

    /** Covers whose GET answers 200 with no `env`. */
    val bareCovers = mutableSetOf<String>()

    /** The next log post lands and then its answer is lost (the phone sees the network fail). */
    var loseNextPostAnswer = false

    /** The space's cover cap (the Worker's is 300) and the bytes of envelopes it holds (24 MiB). */
    var coverLimit = 300
    var coverBytesLimit = 24L * 1024 * 1024

    private fun coverSize(env: SyncEnvelope) = (env.n.length + env.c.length + 20).toLong()

    override suspend fun coverList(auth: DeviceAuth, spaceId: String): SyncResult<CoverList> {
        calls += "coverList"
        forced("coverList")?.let { return it }
        if (noCoverRoutes) return err(404, SyncErrorCode.NOT_FOUND)
        val (space, _) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        val list = space.covers.map { (cid, v) -> CoverListing(cid, coverSize(v.first), v.second) }
        if (coverListBare) return SyncResult.Ok(CoverList(list, null, null, serverNow)) // a 200 that says nothing of totals
        return SyncResult.Ok(CoverList(list, list.size, list.sumOf { it.size }, serverNow))
    }

    override suspend fun putCover(auth: DeviceAuth, spaceId: String, cid: String, env: SyncEnvelope): SyncResult<CoverStored> {
        calls += "putCover:$cid"
        forced("putCover")?.let { return it }
        if (noCoverRoutes) return err(404, SyncErrorCode.NOT_FOUND)
        val (space, _) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        if (env.e != 0 || env.p != null) return err(400, SyncErrorCode.BAD_REQUEST)
        if (env.c.length > 700_000) return err(413, SyncErrorCode.TOO_LARGE)
        val have = space.covers[cid]
        if (have != null) return if (have.first == env) SyncResult.Ok(CoverStored(cid, coverSize(env), have.second)) else err(409, SyncErrorCode.EXISTS)
        if (space.covers.size >= coverLimit || space.covers.values.sumOf { coverSize(it.first) } + coverSize(env) > coverBytesLimit) {
            return err(413, SyncErrorCode.COVERS_FULL)
        }
        space.covers[cid] = env to ++serverNow
        return SyncResult.Ok(CoverStored(cid, coverSize(env), serverNow))
    }

    override suspend fun getCover(auth: DeviceAuth, spaceId: String, cid: String): SyncResult<CoverGot> {
        calls += "getCover:$cid"
        forced("getCover")?.let { return it }
        if (noCoverRoutes) return err(404, SyncErrorCode.NOT_FOUND)
        val (space, _) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        val v = space.covers[cid] ?: return err(404, SyncErrorCode.NOT_FOUND)
        if (cid in bareCovers) return SyncResult.Ok(CoverGot(cid, v.second, null))
        return SyncResult.Ok(CoverGot(cid, v.second, v.first))
    }

    override suspend fun deleteCover(auth: DeviceAuth, spaceId: String, cid: String): SyncResult<Unit> {
        calls += "deleteCover:$cid"
        forced("deleteCover")?.let { return it }
        if (noCoverRoutes) return err(404, SyncErrorCode.NOT_FOUND)
        val (space, _) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        space.covers.remove(cid)
        return SyncResult.Ok(Unit)
    }

    /** Each snapshot part is answered `complete: false`, as when another device took the staging over (review M1). */
    var snapshotTakenOver = false

    override suspend fun snapshotPart(auth: DeviceAuth, spaceId: String, part: Int): SyncResult<SnapshotPartInfo> {
        calls += "snapshotPart:$part"
        val (space, _) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        return space.snapshot.getOrNull(part)?.let { SyncResult.Ok(it) } ?: err(404, SyncErrorCode.NOT_FOUND)
    }

    /** Handoff slots by `"now:<device>"` / `"queue:<device>"`, stamped by [clock] (strictly increasing per slot). */
    val handoffSlots = LinkedHashMap<String, StoredSlot>()
    var clock = 10_000L

    override suspend fun putSlot(auth: DeviceAuth, spaceId: String, slot: String, env: SyncEnvelope): SyncResult<SlotWritten> {
        calls += "putSlot:$slot"
        forced("putSlot")?.let { return it }
        val (space, _) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        if (space.rotationDue) return err(409, SyncErrorCode.ROTATION_DUE)
        if (env.e != space.epoch) return err(409, SyncErrorCode.EPOCH)
        val name = "$slot:${auth.deviceId}"
        val at = maxOf(clock, (handoffSlots[name]?.serverAt ?: 0) + 1)
        handoffSlots[name] = StoredSlot(auth.deviceId, at, env)
        return SyncResult.Ok(SlotWritten(at))
    }

    override suspend fun nowSlots(auth: DeviceAuth, spaceId: String): SyncResult<NowSlots> {
        calls += "nowSlots"
        member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        val slots = handoffSlots.filterKeys { it.startsWith("now:") }.values.sortedByDescending { it.serverAt }
        return SyncResult.Ok(NowSlots(slots, clock))
    }

    override suspend fun queueSlot(auth: DeviceAuth, spaceId: String, deviceId: String): SyncResult<StoredSlot> {
        calls += "queueSlot"
        member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        return handoffSlots["queue:$deviceId"]?.let { SyncResult.Ok(it) } ?: err(404, SyncErrorCode.NOT_FOUND)
    }

    /** One-off sends: sendId → (to, from, count, parts by index, serverAt). */
    class Send(val to: String, val from: String, val count: Int, val serverAt: Long) {
        val parts = HashMap<Int, SyncEnvelope>()
    }

    val sends = LinkedHashMap<String, Send>()

    /** The next send's last part is answered `complete: false` (an unfinished send the server dropped meanwhile). */
    var incompleteOnce = false

    /** The next part PUT lands but its answer is lost (and the take-back after it can't reach the server either). */
    var landThenLose = false
    private var loseDelete = false

    /** Sends waiting per device before `409 inbox_full` (the Worker's is 8). */
    var sendsPerDevice = 8

    override suspend fun putInbox(auth: DeviceAuth, spaceId: String, to: String, sendId: String, part: Int, count: Int, env: SyncEnvelope): SyncResult<InboxPut> {
        calls += "putInbox:$part/$count"
        forced("putInbox")?.let { return it }
        val (space, me) = member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        if (space.rotationDue) return err(409, SyncErrorCode.ROTATION_DUE)
        if (env.e != space.epoch) return err(409, SyncErrorCode.EPOCH)
        if (count !in 1..16 || part !in 0 until count || to == me.id) return err(400, SyncErrorCode.BAD_REQUEST)
        if (to !in space.devices) return err(404, SyncErrorCode.NOT_FOUND)
        val s = sends[sendId]
        if (s == null && sends.values.count { it.to == to } >= sendsPerDevice) return err(409, "inbox_full")
        val send = s ?: Send(to, me.id, count, clock).also { sends[sendId] = it }
        if (send.to != to || send.from != me.id || send.count != count) return err(409, SyncErrorCode.EXISTS)
        send.parts[part] = env
        if (incompleteOnce && part == count - 1) {
            // The server dropped the unfinished send meanwhile: the last part lands alone and the send isn't complete.
            incompleteOnce = false
            send.parts.clear()
            send.parts[part] = env
            return SyncResult.Ok(InboxPut(false))
        }
        if (landThenLose) {
            landThenLose = false
            loseDelete = true
            return SyncResult.Unreachable("answer lost")
        }
        return SyncResult.Ok(InboxPut(send.parts.size == count))
    }

    override suspend fun inbox(auth: DeviceAuth, spaceId: String): SyncResult<InboxList> {
        calls += "inbox"
        member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        val mine = sends.filter { (_, s) -> s.to == auth.deviceId && s.parts.size == s.count }
            .map { (id, s) -> InboxListing(id, s.from, s.count, 0, s.serverAt) }.sortedByDescending { it.serverAt }
        return SyncResult.Ok(InboxList(mine))
    }

    override suspend fun inboxPart(auth: DeviceAuth, spaceId: String, sendId: String, part: Int): SyncResult<InboxPart> {
        calls += "inboxPart:$part"
        member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        val s = sends[sendId]?.takeIf { it.to == auth.deviceId && it.parts.size == it.count } ?: return err(404, SyncErrorCode.NOT_FOUND)
        val env = s.parts[part] ?: return err(404, SyncErrorCode.NOT_FOUND)
        return SyncResult.Ok(InboxPart(sendId, part, s.count, s.from, s.serverAt, env))
    }

    override suspend fun deleteInbox(auth: DeviceAuth, spaceId: String, sendId: String): SyncResult<Unit> {
        calls += "deleteInbox"
        if (loseDelete) {
            loseDelete = false
            return SyncResult.Unreachable("offline")
        }
        member(auth, spaceId) ?: return err(401, SyncErrorCode.REVOKED)
        val s = sends[sendId]?.takeIf { it.to == auth.deviceId || it.from == auth.deviceId } ?: return err(404, SyncErrorCode.NOT_FOUND)
        sends.remove(sendId)
        return SyncResult.Ok(Unit)
    }
}


/**
 * Stash on the web, scripted: its device id, token and long-term key, an ephemeral key and pair secret per code, its
 * pairing label, and the reply it posts once "its user" confirmed (sync-v1 §3.4), with the same primitives the phone uses.
 */
class FakeBrowser(
    private val server: FakeSyncServer,
    val name: String = "Chrome on Windows",
    val deviceId: String = WebLinkIds.newDeviceId(),
) {
    val token: ByteArray = SyncCrypto.randomBytes(32)
    val deviceKey: KeyPair = SyncCrypto.newKeyPair()
    val pub: ByteArray = SyncCrypto.rawPublicKey(deviceKey.public as ECPublicKey)
    val auth = DeviceAuth(deviceId, token)

    lateinit var pairId: String
    lateinit var pairSecret: ByteArray
    lateinit var eB: KeyPair
    lateinit var eBPub: ByteArray

    /** The code this browser computes from the phone's answer; null before one arrived. */
    var code: String? = null
    var kpair: ByteArray? = null
    var answer: SyncKeys.PairAnswer? = null

    fun label() = SyncKeys.Label(name, "web", deviceId, pub)

    /** Opens a code (`POST /v1/pair` through the player) and returns the QR link. */
    fun openCode(): String {
        pairId = Base64Url.encode(SyncCrypto.randomBytes(16))
        pairSecret = SyncCrypto.randomBytes(16)
        eB = SyncCrypto.newKeyPair()
        eBPub = SyncCrypto.rawPublicKey(eB.public as ECPublicKey)
        val labelCt = SyncCrypto.seal(SyncKeys.pairLabelKey(pairSecret), "pair", 0, SyncCrypto.Place.label(deviceId), SyncKeys.labelJson(label()))
        server.openSlot(pairId, DeviceRecord(deviceId, SyncCrypto.tokenHash(token), Base64Url.encode(pub), labelCt))
        return SyncKeys.qrLink(pairId, pairSecret, eBPub)
    }

    /** Reads the phone's answer as the browser does: Kpair from its own label (what it put in the slot), the code, the answer. */
    fun readAnswer(slot: FakeSyncServer.Slot) {
        val k = deriveKpair(slot)
        answer = SyncKeys.readPairAnswer(SyncCrypto.open(k, "pair", SyncCrypto.Place.pairAnswer(pairId), slot.answer!!.ct))
    }

    /** Kpair and the code from the phone's ephemeral key and this browser's own label (what it put in the slot). */
    fun deriveKpair(slot: FakeSyncServer.Slot): ByteArray {
        val ePPub = Base64Url.decode(slot.answer!!.phonePub)
        val k = SyncKeys.pairKey(eB.private, ePPub, pairSecret, pairId, eBPub, ePPub, deviceId, pub)
        kpair = k
        code = SyncKeys.pairCode(k)
        return k
    }

    /** The user confirmed the code: post the reply under Kpair, with [space] only when granting its own. */
    fun reply(space: SyncKeys.SpaceGrant? = null) {
        val doc = buildJsonObject {
            put("kind", "stash-pair-reply")
            put("v", 1)
            if (space != null) {
                put(
                    "space",
                    buildJsonObject {
                        put("id", space.id)
                        put("k", Base64Url.encode(space.k))
                        put("epoch", space.epoch)
                    },
                )
            }
        }
        server.postReply(pairId, SyncCrypto.seal(kpair!!, "pair", 0, SyncCrypto.Place.pairReply(pairId), doc.toString()))
    }

    /** Opens its own label in a space as the phone would (to check what a sponsor or rotator sealed). */
    fun openOwnLabel(spaceId: String, k: ByteArray): SyncKeys.Label {
        val env = server.spaces.getValue(spaceId).devices.getValue(deviceId).labelCt!!
        return SyncKeys.readLabel(SyncCrypto.open(SyncCrypto.dataKey(k, spaceId), spaceId, SyncCrypto.Place.label(deviceId), env), deviceId)
    }

    /** Reads its key envelope for [epoch] and checks the proof under [prev], as the browser does after a rotation. */
    fun openKey(spaceId: String, epoch: Int, prev: ByteArray): SyncKeys.NextKey {
        val env = server.spaces.getValue(spaceId).envelopes.getValue(deviceId to epoch)
        return SyncKeys.openKeyEnvelope(env, spaceId, deviceId, deviceKey.private, pub, prev, epoch - 1)
    }
}

/** [WebLinkStore] in memory, with a software device key. */
class InMemoryWebLinkStore : WebLinkStore {
    var id: LinkIdentity? = null
    var sp: LinkedSpace? = null
    var rosterList: List<RosterEntry> = emptyList()
    var wiped = 0

    /** Every read throws, as a Keystore hiccup does (LinkStoreUnavailable). */
    var failReads = false

    /** The device key is definitely gone: identity() is null while the token still reads. */
    var keyGone = false

    /** Goes up on each saveRoster, wipe and createIdentity, as the real store's does. Setting [rosterList] directly doesn't. */
    override val rosterVersion = kotlinx.coroutines.flow.MutableStateFlow(0L)

    override suspend fun identity(): LinkIdentity? {
        if (failReads) throw com.stash.core.data.weblink.store.LinkStoreUnavailable(java.security.KeyStoreException("busy"))
        return if (keyGone) null else id
    }

    override suspend fun deviceToken(): Pair<String, ByteArray>? = id?.let { it.deviceId to it.token }

    override suspend fun createIdentity(name: String): LinkIdentity {
        val pair = SyncCrypto.newKeyPair()
        return LinkIdentity(WebLinkIds.newDeviceId(), SyncCrypto.randomBytes(32), SyncCrypto.rawPublicKey(pair.public as ECPublicKey), pair.private, name)
            .also { id = it; sp = null; rosterList = emptyList(); notesKept = null; rosterVersion.value++ }
    }

    override suspend fun setName(name: String) {
        val now = id ?: return
        id = LinkIdentity(now.deviceId, now.token, now.devicePub, now.devicePriv, name)
        remembered = name
    }

    /** The phone's name kept apart from the link, as the real store's file keeps it: [wipe] leaves it (and takes up the last one). */
    var remembered: String? = null

    override suspend fun rememberedName(): String? = remembered

    override suspend fun space(): LinkedSpace? {
        if (failReads) throw com.stash.core.data.weblink.store.LinkStoreUnavailable(java.security.KeyStoreException("busy"))
        return sp
    }

    override suspend fun saveSpace(space: LinkedSpace) {
        sp = space
    }

    override suspend fun roster() = rosterList

    override suspend fun saveRoster(entries: List<RosterEntry>) {
        rosterList = entries
        rosterVersion.value++
    }

    override suspend fun wipe() {
        wiped++
        id?.let { remembered = it.name }
        keyGone = false
        id = null
        sp = null
        rosterList = emptyList()
        notesKept = null
        rosterVersion.value++
    }

    /** What [saveNotes] kept, as the real store's file holds it (only for the space it names). */
    var notesKept: com.stash.core.data.weblink.store.LinkNotes? = null

    override suspend fun notes(): com.stash.core.data.weblink.store.LinkNotes? {
        val s = space() ?: return null
        return notesKept?.takeIf { it.spaceId == s.spaceId } ?: com.stash.core.data.weblink.store.LinkNotes(s.spaceId)
    }

    override suspend fun saveNotes(notes: com.stash.core.data.weblink.store.LinkNotes) {
        if (sp?.spaceId == notes.spaceId) notesKept = notes
    }
}
