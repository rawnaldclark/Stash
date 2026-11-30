package com.stash.core.data.weblink.account

import android.os.Build
import android.util.Log
import com.stash.core.data.weblink.Base64Url
import com.stash.core.data.weblink.DeviceAuth
import com.stash.core.data.weblink.SyncApi
import com.stash.core.data.weblink.SyncCrypto
import com.stash.core.data.weblink.SyncCryptoException
import com.stash.core.data.weblink.SyncErrorCode
import com.stash.core.data.weblink.SyncKeys
import com.stash.core.data.weblink.SyncResult
import com.stash.core.data.weblink.WebLinkIds
import com.stash.core.data.weblink.WebLinkRepository
import com.stash.core.data.weblink.WebLinkResult
import com.stash.core.data.weblink.WebLinkStatus
import com.stash.core.data.weblink.mirror.MirrorEngine
import com.stash.core.data.weblink.store.LinkIdentity
import com.stash.core.data.weblink.store.LinkedSpace
import com.stash.core.data.weblink.store.WebLinkStore
import com.stash.core.data.weblink.store.nameForNewIdentity
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What Your Stash shows of the account. */
sealed interface AccountState {
    /** Not read yet. */
    data object Loading : AccountState

    /**
     * The account's sealed file can't be read just now (a Keystore hiccup): neither signed in nor out. Read again on the next
     * [AccountRepository.load].
     */
    data object Unreadable : AccountState

    /** No account on this phone. [linked]: it is linked to a browser or computer the old way. */
    data class SignedOut(val linked: Boolean) : AccountState

    /**
     * This phone is in the space of the account [name] but doesn't hold the account's key: it was added by scanning a code
     * and never signed in, or ([oldKey]) the key it holds is from before a "sign out everywhere". It syncs, but can't change
     * the password or finish a key change. Signing in fixes it (and takes the account's current key).
     */
    data class Member(val name: String, val oldKey: Boolean = false) : AccountState

    data class SignedIn(
        val name: String,
        /** The listening choice; null: not made yet (a sign-up that stopped before it). */
        val sharing: Boolean?,
        val hasRecoveryCode: Boolean,
        /** When the account would be deleted if nobody opened it (server time, ms); 0: not known yet. */
        val expiresAt: Long,
        /** Signed in with the recovery code: a new password comes first. */
        val mustSetPassword: Boolean,
        /** Another device changed the password: say so once. */
        val passwordChangedElsewhere: Boolean,
        /** The sign-up step still owed here ([LocalAccount.SETUP_RECORD], [LocalAccount.SETUP_RECOVERY]), or null. */
        val setup: String?,
        /** A "sign out everywhere" from this phone went without an answer: it is run again to finish ([LocalAccount.pendingKey]). */
        val everywhereUnfinished: Boolean = false,
    ) : AccountState
}

/** Why an account action stopped. The screen puts each into words (`strings.xml`). */
sealed interface AccountProblem {
    /** The sync service wasn't reached. */
    data object Offline : AccountProblem

    /** A wrong name or password: one answer for both, as the server gives. */
    data object Denied : AccountProblem

    /** Too many wrong tries: wait [seconds]. */
    data class Wait(val seconds: Long) : AccountProblem

    /** Too many requests of another kind: slow down. */
    data object Busy : AccountProblem

    /** The name is in use, held or reserved. */
    data object Taken : AccountProblem

    /** The account already has 3 phones. */
    data object Full : AccountProblem

    /** A "sign out everywhere" is under way on another device: try again shortly. */
    data object HalfSignedOut : AccountProblem

    /** What the server handed over doesn't open or doesn't verify: nothing was joined. */
    data object CantOpen : AccountProblem

    /** The account asks for something this build doesn't know (other parameters, a newer format). */
    data object UpdateApp : AccountProblem

    /** The phone couldn't give Argon2id the memory the account's parameters ask for. */
    data object NoMemory : AccountProblem

    /** What was typed is not a recovery code. */
    data object NotACode : AccountProblem

    /** Not a name or a password the rules allow (the screen checks first, so this is a bug or a race). */
    data object NotAllowed : AccountProblem

    /** This phone's link already belongs to an account. */
    data object HasAccount : AccountProblem

    /** This phone is not signed in (any more). */
    data object NotSignedIn : AccountProblem

    /** Argon2id didn't finish within its time limit on this phone. */
    data object TooSlow : AccountProblem

    /**
     * The name is taken, right after a sign-up for that same name whose answer never arrived: it is most likely this
     * listener's own account, made a moment ago. The screen offers to sign in.
     */
    data object TakenMaybeYours : AccountProblem

    /**
     * This phone's key for the account is from before a "sign out everywhere" ([LocalAccount.stale]): sealing it into a new
     * vault would replace the account's only copy of its real key. Sign in again first.
     */
    data object OldKey : AccountProblem

    /** A "sign out everywhere" from this phone hasn't finished (its answer never came): run it again first. */
    data object EverywhereUnfinished : AccountProblem

    /** An earlier Argon2id run (given up on, or left with Cancel) is still finishing and holding its memory: try again shortly. */
    data object StillWorking : AccountProblem

    /** Anything else: it didn't finish. */
    data object Unfinished : AccountProblem
}

sealed interface AccountResult {
    data object Ok : AccountResult
    data class Failed(val problem: AccountProblem) : AccountResult
}

/**
 * Stash accounts on the phone (design 2026-11-28 §4; MP3APK `infra/sync-worker/README.md` "Accounts"; the working reference
 * is that Worker's `scripts/account-peer.mjs`): creating an account around a new space or the phone's linked one, signing in
 * with the password or the recovery code, joining with the ticket, a new password, a new recovery code, the listening
 * choice, sign out everywhere, sign out of this phone, delete. The crypto is [AccountCrypto]; the link underneath (keys,
 * roster, rotation) stays [WebLinkRepository]'s, which this drives; mirroring stays [MirrorEngine]'s.
 *
 * Every action ends in an [AccountResult], never an exception. One action at a time (a [Mutex]); the slow step, Argon2id,
 * runs on `Dispatchers.Default`.
 */
@Singleton
class AccountRepository internal constructor(
    private val api: SyncApi,
    private val store: WebLinkStore,
    private val repo: WebLinkRepository,
    private val keeper: AccountKeeper,
    private val argon2: Argon2id,
    private val engine: MirrorEngine?,
    /** The phone's model: the name a new identity takes when the phone never had one ([nameForNewIdentity]). */
    private val deviceName: () -> String,
    /** How long one Argon2id run may take before the action gives up ([AccountProblem.TooSlow]). */
    private val deriveLimitMs: Long = DERIVE_LIMIT_MS,
) {
    @Inject constructor(api: SyncApi, store: WebLinkStore, repo: WebLinkRepository, keeper: AccountKeeper, argon2: Argon2id, engine: MirrorEngine) :
        this(api, store, repo, keeper, argon2, engine, { Build.MODEL ?: "Phone" }, DERIVE_LIMIT_MS)

    private val mutex = Mutex()
    private val _state = MutableStateFlow<AccountState>(AccountState.Loading)
    val state: StateFlow<AccountState> = _state.asStateFlow()

    private class Stop(val problem: AccountProblem) : Exception()

    /** A sign-up whose answer never arrived: sent again as it was, so the server answers as the first time. */
    private class Pending(val name: String, val passwordHash: ByteArray, val body: AccountCreateBody, val account: AccountKey, val space: LinkedSpace?, val madeIdentity: Boolean)

    private var pending: Pending? = null

    /** The name of a sign-up whose answer was lost and whose draft is gone: a later "taken" for it is probably its own account. */
    private var lostAnswerFor: String? = null

    /** Argon2id runs here, apart from the caller: the caller can stop waiting at once (leaving "Opening your Stash"), and a time limit can pass. */
    private val slow = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * The last Argon2id run. One the caller stopped waiting for (Cancel, or its time limit) can't be interrupted and keeps
     * its 64 MiB or more until it ends: no new run starts before then ([AccountProblem.StillWorking]), so tries can't stack.
     */
    @Volatile private var deriving: Job? = null

    /** An Argon2id run is still going (tests wait on it). */
    internal val deriveRunning: Boolean get() = deriving?.isActive == true

    /**
     * The sign-up was abandoned: its draft (the request with its proof and sealed vault, and the new account key) is
     * dropped. A sign-up for the same name that then finds it taken is told it may be its own ([AccountProblem.TakenMaybeYours]).
     */
    fun forgetDraft() {
        // In a scope of its own: the screen that calls this is going away, and its own scope with it.
        slow.launch { forgetDraftNow() }
    }

    internal suspend fun forgetDraftNow() = mutex.withLock {
        val p = pending
        if (p != null && draftSent) lostAnswerFor = p.name
        pending = null
        draftSent = false
    }

    /** The draft was sent at least once without an answer the phone could read. */
    private var draftSent = false

    // -------------------------------------------------------------------------------------------- reading

    /** Reads the stored state (no network). */
    suspend fun load() {
        try {
            publish()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "account state unreadable: ${e.javaClass.simpleName}")
        }
    }

    /** Reads the space and, signed in, the account: the choice, the recovery code's state, the expiry, a changed password. */
    suspend fun refresh(): AccountResult = act {
        repo.refresh()
        val a = keeper.current()
        val id = store.identity()
        if (a != null && id != null) {
            when (val r = api.account(auth(id), a.spaceId)) {
                is SyncResult.Ok -> {
                    val info = r.value
                    // Every rewrite of the account's record happens under the link's lock, as the space's do. Only the
                    // space's word (read just above) moves the key; the account's own keyEpoch can be ahead of it while a
                    // "sign out everywhere" is half way, so here it is only the password's notice.
                    repo.locked {
                        keeper.update { it.copy(record = info.record, recovery = info.recovery, expiresAt = info.expiresAt) }
                        keeper.passwordSeen(a.spaceId, info.pwChangedAt)
                    }
                }
                is SyncResult.Error -> when {
                    r.revoked -> repo.refresh()
                    // The space has no account any more (a sign-up that never finished on the server): a plain link again.
                    r.code == SyncErrorCode.NO_ACCOUNT -> repo.locked { keeper.forget() }
                    else -> throw Stop(problemOf(r))
                }
                is SyncResult.Unreachable -> throw Stop(AccountProblem.Offline)
            }
        }
    }

    /** "Password changed on another device" was shown. (An [AccountResult] like every action: a file that can't be written is not a crash.) */
    suspend fun passwordNoticeShown(): AccountResult = act {
        repo.locked { keeper.update { it.copy(passwordChangedElsewhere = false) } }
    }

    // -------------------------------------------------------------------------------------------- create

    /**
     * Makes the account [name] with [password] and the listening choice [sharing] (it travels in the request, with the
     * wording's version: an account is never made without one). A phone that is linked turns its space into the account's
     * (nothing moves); one that is not makes a new space with itself in it. No recovery code yet: "I've saved it" on the
     * next step registers one ([saveRecoveryCode]), "Skip anyway" none ([skipRecoveryCode]). As the web does (sync-v1 §11.5).
     */
    suspend fun create(name: String, password: String, sharing: Boolean): AccountResult = act {
        if (!AccountRules.isName(name) || AccountRules.checkPassword(password, name) != null) throw Stop(AccountProblem.NotAllowed)
        val passwordHash = SyncCrypto.sha256(AccountCrypto.passwordBytes(password))
        val again = pending?.takeIf { it.name == name && SyncCrypto.sameBytes(it.passwordHash, passwordHash) && it.body.record?.on == sharing }
        if (again == null) {
            pending = null
            // The slow part first, before anything is made or changed.
            val kdf = AccountCrypto.newKdf()
            val keys = derive(password, kdf)
            val account = AccountCrypto.newAccountKey()
            val vaultPw = AccountCrypto.sealVault(keys.wrapKey, account.pkcs8(), name, AccountCrypto.VAULT_PASSWORD)
            repo.locked { prepareCreate(name, passwordHash, kdf, keys, account, vaultPw, RecordChoice(sharing, RECORD_WORDING)) }
        }
        repo.locked { sendCreate() }
    }

    private suspend fun prepareCreate(name: String, passwordHash: ByteArray, kdf: AccountKdf, keys: PasswordKeys, account: AccountKey, vaultPw: AccountVault, record: RecordChoice) {
        var id = store.identity()
        var sp = store.space()
        val common = { envelope: com.stash.core.data.weblink.SyncEnvelope, space: AccountSpace ->
            AccountCreateBody(name, kdf, Base64Url.encode(keys.authKey), vaultPw, Base64Url.encode(account.pub), record = record, envelope = envelope, space = space)
        }
        if (id != null && sp != null) {
            // Linked: the space becomes the account's. Its key must be current and sealed for the devices that hold it.
            if (repo.refreshLocked() !is WebLinkResult.Ok) throw Stop(AccountProblem.Offline)
            val linked = repo.status.value as? WebLinkStatus.Linked ?: throw Stop(AccountProblem.Unfinished)
            if (linked.account != null) throw Stop(AccountProblem.HasAccount)
            sp = store.space() ?: throw Stop(AccountProblem.Unfinished)
            val envelope = AccountCrypto.sealSpaceKey(sp.k, sp.spaceId, sp.epoch, linked.devices.map { it.id }, account)
            pending = Pending(name, passwordHash, common(envelope, AccountSpace(id = sp.spaceId)), account, null, madeIdentity = false)
            return
        }
        val made = id == null
        if (id == null) id = store.createIdentity(store.nameForNewIdentity(deviceName()))
        val spaceId = WebLinkIds.newSpaceId()
        val k = SyncCrypto.randomBytes(SyncCrypto.KEY_BYTES)
        val device = NewDevice(id.deviceId, TYPE_PHONE, Base64Url.encode(id.devicePub), SyncCrypto.tokenHash(id.token), labelFor(id, spaceId, 1, k))
        val envelope = AccountCrypto.sealSpaceKey(k, spaceId, 1, listOf(id.deviceId), account)
        pending = Pending(name, passwordHash, common(envelope, AccountSpace(create = NewSpace(spaceId, device))), account, LinkedSpace(spaceId, 1, k), made)
    }

    private suspend fun sendCreate() {
        val p = pending ?: throw Stop(AccountProblem.Unfinished)
        val id = store.identity() ?: throw Stop(AccountProblem.Unfinished)
        // Set before it goes: from here the server may make the account whether or not an answer is read (a cancelled
        // caller included), so a draft dropped later still says its name may already be taken by itself.
        draftSent = true
        val created = when (val r = api.accountCreate(auth(id), p.body)) {
            is SyncResult.Ok -> r.value
            is SyncResult.Unreachable -> throw Stop(AccountProblem.Offline) // kept: the same request goes again
            is SyncResult.Error -> {
                // A server that may not have answered its own work (5xx, 429) keeps the request for another try.
                val keep = r.status >= 500 || r.status == 429
                if (!keep) {
                    pending = null
                    draftSent = false
                    // An identity made only for this sign-up, with no space to show for it, goes again.
                    if (p.madeIdentity && store.space() == null) store.wipe()
                }
                // Taken, after a sign-up for this very name went unanswered and its draft was dropped: probably its own.
                if (r.code == SyncErrorCode.TAKEN && lostAnswerFor == p.name) throw Stop(AccountProblem.TakenMaybeYours)
                throw Stop(problemOf(r))
            }
        }
        // The account exists: its space and its key are stored now, never cut short by the caller going away.
        withContext(NonCancellable) {
            if (p.space != null) {
                store.saveSpace(p.space)
                store.saveRoster(emptyList())
            }
            keeper.save(
                LocalAccount(
                    name = created.name, spaceId = created.spaceId, keyEpoch = created.keyEpoch,
                    pub = Base64Url.encode(p.account.pub), pkcs8 = Base64Url.encode(p.account.pkcs8()),
                    record = p.body.record?.let { AccountRecord(it.on, created.createdAt, it.wording) },
                    recovery = false, expiresAt = created.expiresAt, setup = LocalAccount.SETUP_RECOVERY,
                ),
            )
            // Only once it is stored: a draft kept until then is sent again, and answered as the first time.
            pending = null
            draftSent = false
            lostAnswerFor = null
        }
        repo.refreshLocked()
    }

    /** The listening choice (design §6.2). Stored with the account and nothing more: the service that acts on it is phase A3. */
    suspend fun setSharing(on: Boolean): AccountResult = act {
        val (a, id) = signedIn()
        val r = api.accountRecord(auth(id), a.spaceId, RecordChoice(on, RECORD_WORDING)).orStop()
        // The server took it: stored whatever the caller does now (a screen left mid-way cancels its scope).
        withContext(NonCancellable) {
            repo.locked { keeper.update { it.copy(record = r.record, setup = if (it.setup == LocalAccount.SETUP_RECORD) LocalAccount.SETUP_RECOVERY else it.setup) } }
        }
    }

    /**
     * Makes [code] ([AccountCrypto.newRecoveryCode], shown to the listener by the caller) the account's recovery code. The
     * old one stops working. Derived with the account's salt as the server holds it now, never a remembered one: a stale
     * salt would quietly make a code that opens nothing. The vault seals this phone's key, so the key must be the account's
     * ([currentKey]).
     */
    suspend fun saveRecoveryCode(code: String): AccountResult = act {
        val (a, id) = signedIn()
        val salt = api.accountStart(a.name).orStop().kdf.salt
        val rec = try {
            AccountCrypto.deriveRecovery(code, salt)
        } catch (e: SyncCryptoException) {
            throw Stop(AccountProblem.NotACode)
        }
        val now = currentKey(id)
        val vault = AccountCrypto.sealVault(rec.recWrap, now.key().pkcs8(), now.name, AccountCrypto.VAULT_RECOVERY)
        api.accountRecovery(auth(id), now.spaceId, AccountRecoveryBody(Base64Url.encode(rec.recAuth), vault)).orStop()
        withContext(NonCancellable) {
            repo.locked { keeper.update { it.copy(recovery = true, setup = if (it.setup == LocalAccount.SETUP_RECOVERY) null else it.setup) } }
        }
    }

    /**
     * Before this phone seals the account's private key into a vault (a new password, a new recovery code): the key it
     * holds must be the one the server holds. The server keeps whatever vault it is sent, and it replaces the only copy of
     * the account's key there, so an old key sealed into it would lock every later sign-in out.
     *
     * The space is read first: a "sign out everywhere" from this phone whose answer was lost is taken up there, or this
     * phone's key is found old ([AccountKeeper.spaceSeen]). Then the account itself: its key moves before the space's does,
     * so a "sign out everywhere" half way (on this phone or another) shows only there. A sign-out still waiting for its
     * answer refuses too: its request may still land, after this vault, with another key.
     */
    private suspend fun currentKey(id: LinkIdentity): LocalAccount {
        val before = keeper.current() ?: throw Stop(AccountProblem.NotSignedIn)
        val seen = api.space(auth(id), before.spaceId).orStop().account ?: throw Stop(AccountProblem.NotSignedIn)
        repo.locked { keeper.spaceSeen(before.spaceId, seen) }
        val a = keeper.current() ?: throw Stop(AccountProblem.NotSignedIn)
        when {
            a.stale || seen.keyEpoch != a.keyEpoch -> throw Stop(AccountProblem.OldKey)
            a.pendingKey != null -> throw Stop(AccountProblem.EverywhereUnfinished)
        }
        val held = api.account(auth(id), a.spaceId).orStop().keyEpoch
        if (held != a.keyEpoch) throw Stop(AccountProblem.HalfSignedOut)
        return a
    }

    /** "Skip anyway": the sign-up ends with no recovery code. */
    suspend fun skipRecoveryCode(): AccountResult = act {
        repo.locked { keeper.update { if (it.setup == LocalAccount.SETUP_RECOVERY) it.copy(setup = null) else it } }
    }

    // -------------------------------------------------------------------------------------------- sign in

    /**
     * Signs in to [name] with the password, or ([byCode]) the recovery code, which then requires a new password
     * ([AccountState.SignedIn.mustSetPassword]). The phone opens the vault, then the account's key envelope (checking its
     * proof), joins with the ticket writing its own label, and leaves a plain link it was in before. Nothing changes on this
     * phone until the join is in. The first merge is the mirror's next run ([firstSync]).
     */
    suspend fun signIn(name: String, secret: String, byCode: Boolean): AccountResult = act {
        if (!AccountRules.isName(name)) throw Stop(AccountProblem.Denied)
        val kdf = api.accountStart(name).orStop().kdf
        val proof: ByteArray
        val wrap: ByteArray
        if (byCode) {
            val rec = try {
                AccountCrypto.deriveRecovery(secret, kdf.salt)
            } catch (e: SyncCryptoException) {
                throw Stop(AccountProblem.NotACode)
            }
            proof = rec.recAuth
            wrap = rec.recWrap
        } else {
            val keys = derive(secret, kdf)
            proof = keys.authKey
            wrap = keys.wrapKey
        }
        repo.locked { joinAccount(name, proof, wrap, byCode) }
    }

    private suspend fun joinAccount(name: String, proof: ByteArray, wrap: ByteArray, byCode: Boolean) {
        val before = store.identity()
        val id = before ?: store.createIdentity(store.nameForNewIdentity(deviceName()))
        val old = store.space()
        val undo: suspend () -> Unit = { if (before == null && store.space() == null) store.wipe() }
        // The join went and its answer didn't come back (offline, a 5xx): the server may have this device in the space by now.
        // Its identity then stays, so the next try is answered `member` and adopted, instead of joining a second device.
        var answerLost = false
        val device = NewDevice(id.deviceId, TYPE_PHONE, Base64Url.encode(id.devicePub), SyncCrypto.tokenHash(id.token))
        val which = if (byCode) AccountCrypto.VAULT_RECOVERY else AccountCrypto.VAULT_PASSWORD
        try {
            for (attempt in 0..1) {
                val body = AccountLoginBody(name, if (byCode) null else Base64Url.encode(proof), if (byCode) Base64Url.encode(proof) else null, device)
                val login = api.accountLogin(body).orStop()
                // The vault, then the envelope: everything the server handed over is checked with keys it never had.
                val account: AccountKey
                val space: LinkedSpace
                try {
                    account = AccountCrypto.accountKeyFromPkcs8(AccountCrypto.openVault(wrap, login.vault, name, which))
                    if (Base64Url.encode(account.pub) != login.pub) throw Stop(AccountProblem.CantOpen)
                    val env = login.envelope ?: throw Stop(AccountProblem.HalfSignedOut)
                    val opened = AccountCrypto.openSpaceKey(env, login.spaceId, account)
                    if (opened.epoch != login.epoch) throw Stop(AccountProblem.CantOpen)
                    // Keys of earlier epochs that still seal stored data: kept, so this phone can read and compact it.
                    val earlier = login.older.mapNotNull { e ->
                        try {
                            AccountCrypto.openSpaceKey(e, login.spaceId, account).takeIf { it.epoch < opened.epoch }
                        } catch (x: SyncCryptoException) {
                            null
                        }
                    }.sortedByDescending { it.epoch }
                    val prev = earlier.firstOrNull()
                    space = LinkedSpace(
                        login.spaceId, opened.epoch, opened.k, prev?.epoch ?: 0, prev?.k,
                        earlier.drop(1).take(LinkedSpace.KEPT_EPOCHS - 1).associate { it.epoch to it.k },
                    )
                } catch (e: SyncCryptoException) {
                    Log.w(TAG, "sign-in refused here: ${e.message}")
                    throw Stop(AccountProblem.CantOpen)
                }
                // The account's record as it will be stored, complete: which key pair this is and when the password last
                // changed come with the sign-in, and "a new password is owed" (a recovery sign-in) is part of the same write.
                val local = LocalAccount(
                    name = name, spaceId = login.spaceId, keyEpoch = login.keyEpoch ?: 0, pub = Base64Url.encode(account.pub), pkcs8 = Base64Url.encode(account.pkcs8()),
                    pwSeenAt = login.pwChangedAt ?: 0, mustSetPassword = byCode, record = login.record, recovery = login.recovery,
                )
                if (old?.spaceId == login.spaceId) {
                    // Already one of its devices (added by a code, or an old key): it now holds the account's key. Stored
                    // whatever the caller does meanwhile (Cancel on "Opening your Stash").
                    withContext(NonCancellable) { adopt(local, id, null) }
                    repo.refreshLocked()
                    return
                }
                val ticket = login.ticket ?: throw Stop(AccountProblem.HalfSignedOut)
                when (val r = api.joinByTicket(auth(id), login.spaceId, TicketJoinBody(ticket, labelFor(id, login.spaceId, space.epoch, space.k)))) {
                    is SyncResult.Ok -> Unit
                    is SyncResult.Unreachable -> {
                        answerLost = true
                        throw Stop(AccountProblem.Offline)
                    }
                    is SyncResult.Error -> when {
                        // A join whose answer was lost before, now tried again: the server already has this device.
                        r.code == SyncErrorCode.MEMBER -> Unit
                        // The key changed, or the ticket went stale, between the sign-in and the join: sign in once more.
                        (r.code == SyncErrorCode.EPOCH || r.code == SyncErrorCode.DENIED) && attempt == 0 -> continue
                        else -> {
                            if (r.status >= 500) answerLost = true
                            throw Stop(problemOf(r))
                        }
                    }
                }
                // In. The space and the account's record are stored together, before anything else, and never cut short by
                // a cancellation: from here on this phone is the account's, whatever happens next. Only then does the plain
                // link it was in end (best effort: an idle device is dropped there in time anyway).
                withContext(NonCancellable) { adopt(local, id, space) }
                if (old != null) api.removeDevice(auth(id), old.spaceId, "me")
                repo.refreshLocked()
                return
            }
            throw Stop(AccountProblem.Unfinished)
        } catch (e: Stop) {
            if (!answerLost) undo()
            throw e
        }
    }

    /**
     * Stores what a sign-in gave in one step, under the link's lock (the caller holds it): the space (when it is a new one
     * for this phone) and the account's record, with nothing between the two writes that can fail or wait.
     */
    private suspend fun adopt(local: LocalAccount, id: LinkIdentity, space: LinkedSpace?) {
        var record = local
        if (record.keyEpoch < 1) {
            // A server from before sign-ins said which key pair this is: the space says it (the phone is a member by now).
            val named = api.space(auth(id), local.spaceId).orStop().account ?: throw Stop(AccountProblem.CantOpen)
            record = record.copy(keyEpoch = named.keyEpoch, pwSeenAt = named.pwChangedAt)
        }
        if (space != null) {
            store.saveSpace(space)
            store.saveRoster(emptyList())
        }
        keeper.save(record)
    }

    /** The first merge after a sign-in or a sign-up: one mirror run now (likes may leave a question in its status). */
    suspend fun firstSync() {
        try {
            engine?.sync()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "first sync failed: ${e.javaClass.simpleName}")
        }
    }

    // -------------------------------------------------------------------------------------------- password, sign out, delete

    /**
     * A new password, without the old one: this phone holds the account's key, so it seals a new password vault (design
     * §4.4; the screen asks for the screen lock first). The account's salt and parameters stay as the server has them: the
     * recovery code is derived with that salt.
     */
    suspend fun setPassword(password: String): AccountResult = act {
        val (a, id) = signedIn()
        if (AccountRules.checkPassword(password, a.name) != null) throw Stop(AccountProblem.NotAllowed)
        // The salt stays (the recovery code is derived with it). The cost never goes below what a new account gets:
        // whatever `start` answers is only a floor someone else could have lowered.
        val asked = api.accountStart(a.name).orStop().kdf
        try {
            AccountCrypto.checkedSalt(asked)
        } catch (e: SyncCryptoException) {
            throw Stop(AccountProblem.UpdateApp)
        }
        val kdf = asked.copy(m = maxOf(asked.m, AccountCrypto.NEW_M_KIB), t = maxOf(asked.t, AccountCrypto.NEW_T))
        val keys = derive(password, kdf)
        // Checked after the slow part, right before the seal: the key sealed is the account's as the server holds it now.
        val now = currentKey(id)
        val vault = AccountCrypto.sealVault(keys.wrapKey, now.key().pkcs8(), now.name, AccountCrypto.VAULT_PASSWORD)
        val r = api.accountPassword(auth(id), now.spaceId, AccountPasswordBody(kdf, Base64Url.encode(keys.authKey), vault)).orStop()
        withContext(NonCancellable) {
            repo.locked { keeper.update { it.copy(pwSeenAt = r.pwChangedAt, mustSetPassword = false, passwordChangedElsewhere = false) } }
        }
    }

    /**
     * Sign out everywhere (design §4.5): a new account key pair, a new password and salt, a new password vault, every other
     * device removed, then the space key rotated. Also the answer to "someone knows my password". It is sent with no
     * recovery code: the old code stops working here (its vault held the old key), and a new one is shown afterwards and
     * registered only once the listener says it is saved ([saveRecoveryCode]). A code registered before it was ever seen
     * to be saved would be a way in nobody holds.
     *
     * The new key pair is stored ([LocalAccount.pendingKey]) before the request goes: from then on the server may hold it,
     * and an answer lost on the way back would otherwise leave this phone with the old key and the account with a key nobody
     * has. It becomes this phone's key when the answer comes, or when the space later names the next key epoch
     * ([AccountKeeper.spaceSeen]); a definite refusal drops it. A second try reuses it, never a second new one: the first may
     * have landed.
     */
    suspend fun signOutEverywhere(password: String): AccountResult = act {
        val (a, id) = signedIn()
        // An old key signs in first: the waiting key's epoch is taken from this phone's, which must be the space's.
        if (a.stale) throw Stop(AccountProblem.OldKey)
        if (AccountRules.checkPassword(password, a.name) != null) throw Stop(AccountProblem.NotAllowed)
        val kdf = AccountCrypto.newKdf()
        val keys = derive(password, kdf)
        val next = a.pendingKey?.key() ?: AccountCrypto.newAccountKey()
        val nextPub = Base64Url.encode(next.pub)
        val pkcs8 = Base64Url.encode(next.pkcs8())
        val vaultPw = AccountCrypto.sealVault(keys.wrapKey, next.pkcs8(), a.name, AccountCrypto.VAULT_PASSWORD)
        repo.locked {
            for (attempt in 0..1) {
                // The current key, sealed to the new account key: a sign-in can open the space before this phone has rotated.
                // (The read also takes up an earlier try's key, should the space name it by now.)
                if (repo.refreshLocked() is WebLinkResult.Unlinked) throw Stop(AccountProblem.NotSignedIn)
                val sp = store.space() ?: throw Stop(AccountProblem.NotSignedIn)
                val cur = keeper.current() ?: throw Stop(AccountProblem.NotSignedIn)
                if (cur.stale) throw Stop(AccountProblem.OldKey)
                if (cur.pendingKey?.pub != nextPub) keeper.save(cur.copy(pendingKey = PendingKey(nextPub, pkcs8, cur.keyEpoch)))
                val envelope = AccountCrypto.sealSpaceKey(sp.k, sp.spaceId, sp.epoch, listOf(id.deviceId), next)
                val body = AccountResetBody(nextPub, kdf, Base64Url.encode(keys.authKey), vaultPw, envelope = envelope, keep = id.deviceId)
                when (val r = api.accountReset(auth(id), sp.spaceId, body)) {
                    is SyncResult.Ok -> {
                        // The server holds the new key: this phone's from now, whatever the caller does meanwhile.
                        withContext(NonCancellable) {
                            // The answer's own time when it carries one; else 0: the next one read is taken without a notice.
                            keeper.update { it.withNewKey(nextPub, pkcs8, r.value.keyEpoch, r.value.pwChangedAt) }
                            store.saveRoster(emptyList())
                        }
                        // The removal left a rotation due: this phone rotates now, sealing to the new account key.
                        repo.refreshLocked()
                        return@locked
                    }
                    // Kept waiting, and marked: the request may have landed.
                    is SyncResult.Unreachable -> {
                        withContext(NonCancellable) { keeper.update { it.copy(pendingKey = it.pendingKey?.copy(unanswered = true)) } }
                        throw Stop(AccountProblem.Offline)
                    }
                    is SyncResult.Error -> {
                        if (r.code == SyncErrorCode.EPOCH && attempt == 0) continue
                        // Refused before anything changed (the Worker checks before it writes): the waiting key goes, unless an
                        // earlier try with it went unanswered (that one may have landed, and then the account holds this key).
                        // A wait (429) did nothing and keeps it as it is; a server that may have done its work (5xx) keeps it
                        // and marks it.
                        withContext(NonCancellable) {
                            if (r.status in 400..499 && r.status != 429) {
                                keeper.update { if (it.pendingKey?.unanswered == true) it else it.copy(pendingKey = null) }
                            } else if (r.status >= 500) {
                                keeper.update { it.copy(pendingKey = it.pendingKey?.copy(unanswered = true)) }
                            }
                        }
                        throw Stop(problemOf(r))
                    }
                }
            }
        }
    }

    /**
     * Sign out of this phone: it removes itself from the account's devices. Nothing is deleted from the library. The phone
     * ends its own link here, so nothing on the way says "Unlinked from …" ([WebLinkRepository.endingOwnLink]).
     *
     * The page shows "signed out" as soon as the phone is out ([load]): clearing the mirror's record waits for a mirror run
     * in progress (Your Stash starts one each time it opens), and until then the page showed the signed-in layout.
     */
    suspend fun signOut(): AccountResult = act {
        when (val r = repo.endingOwnLink { repo.leave() }) {
            is WebLinkResult.Failed -> throw Stop(AccountProblem.Offline.takeIf { r.message == com.stash.core.data.weblink.WebLinkCopy.OFFLINE } ?: AccountProblem.Unfinished)
            else -> Unit
        }
        // (leave() already forgot the account with the link, under the link's lock.)
        load()
        engine?.forget()
    }

    /**
     * Deletes the account: the name, the vaults and the space on the server. Needs the password (its proof stops a mistake).
     * Every device keeps its library.
     *
     * From the server's answer to this phone's wipe, anything else of this phone's that reaches the server (a sync, a page
     * refresh queued on the link's lock) meets `401 revoked`: that is this deletion, so it says nothing
     * ([WebLinkRepository.endingOwnLink]). The page says "deleted" in its own words.
     *
     * The request goes under the link's lock, marked first ([AccountKeeper.markEnding]): if its answer is lost and the link
     * ends later, that is this phone's own ending, never another device's doing (review C5); said as this deletion only once
     * an account route confirms it ([WebLinkRepository.settleOwnEnding], review M3). A definite refusal (a wrong password)
     * puts the mark back as it was. `no_account`: an earlier try stopped half way, and this one finishes it.
     */
    suspend fun deleteAccount(password: String): AccountResult = act {
        val (a, id) = signedIn()
        val kdf = api.accountStart(a.name).orStop().kdf
        val keys = derive(password, kdf)
        repo.endingOwnLink {
            repo.locked {
                val before = keeper.ending()
                keeper.markEnding(OwnEnding.DELETE)
                when (val r = api.accountDelete(auth(id), a.spaceId, AccountDeleteBody(Base64Url.encode(keys.authKey)))) {
                    is SyncResult.Ok -> Unit
                    // No account behind the space any more: an earlier try stopped half way (the account went, the space
                    // stayed). The deletion is done; this phone leaves the space, as the deletion would have taken it (review M3).
                    is SyncResult.Error -> if (r.code == SyncErrorCode.NO_ACCOUNT) {
                        api.removeDevice(auth(id), a.spaceId, "me")
                    } else {
                        if (r.status in 400..499) withContext(NonCancellable) { keeper.markEnding(before) }
                        throw Stop(problemOf(r))
                    }
                    is SyncResult.Unreachable -> throw Stop(AccountProblem.Offline)
                }
                store.wipe()
                keeper.forget()
            }
            load() // the page shows it at once, not after a mirror run in progress lets go of the mirror (as in [signOut])
            engine?.forget()
            repo.refresh()
        }
    }

    // -------------------------------------------------------------------------------------------- plumbing

    private suspend fun act(block: suspend () -> Unit): AccountResult = mutex.withLock {
        try {
            block()
            AccountResult.Ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: Stop) {
            AccountResult.Failed(e.problem)
        } catch (e: Exception) {
            // A Keystore hiccup, a provider error: the account stays as it is.
            Log.w(TAG, "account action failed: ${e.javaClass.simpleName}")
            AccountResult.Failed(AccountProblem.Unfinished)
        } finally {
            load()
        }
    }

    private suspend fun signedIn(): Pair<LocalAccount, LinkIdentity> {
        val a = keeper.current() ?: throw Stop(AccountProblem.NotSignedIn)
        val id = store.identity() ?: throw Stop(AccountProblem.NotSignedIn)
        return a to id
    }

    /**
     * Argon2id, off the caller's thread, with a time limit. Parameters outside the server's limits are refused before any
     * memory is asked for. It runs in a scope of its own, so a caller that is cancelled (the listener left "Opening your
     * Stash") stops waiting at once; the hash itself can't be interrupted and is left to finish and be dropped.
     */
    private suspend fun derive(password: String, kdf: AccountKdf): PasswordKeys {
        try {
            AccountCrypto.checkedSalt(kdf)
        } catch (e: SyncCryptoException) {
            throw Stop(AccountProblem.UpdateApp)
        }
        // Every caller holds [mutex] (act), so the check and the start below can't interleave with another derive.
        if (deriveRunning) throw Stop(AccountProblem.StillWorking)
        val work = slow.async {
            try {
                Result.success(AccountCrypto.derivePassword(password, kdf, argon2))
            } catch (e: SyncCryptoException) {
                Result.failure(Stop(AccountProblem.UpdateApp))
            } catch (e: OutOfMemoryError) {
                Result.failure(Stop(AccountProblem.NoMemory))
            }
        }
        deriving = work
        // The limit is timed in that scope too (real time, whatever clock the caller's dispatcher keeps).
        val result = slow.async { withTimeoutOrNull(deriveLimitMs) { work.await() } }.await() ?: throw Stop(AccountProblem.TooSlow)
        return result.getOrThrow()
    }

    private fun labelFor(id: LinkIdentity, spaceId: String, epoch: Int, k: ByteArray) = SyncCrypto.seal(
        SyncCrypto.dataKey(k, spaceId), spaceId, epoch, SyncCrypto.Place.label(id.deviceId),
        SyncKeys.labelJson(SyncKeys.Label(id.name, TYPE_PHONE, id.deviceId, id.devicePub)),
    )

    private fun <T> SyncResult<T>.orStop(): T = when (this) {
        is SyncResult.Ok -> value
        is SyncResult.Error -> throw Stop(problemOf(this))
        is SyncResult.Unreachable -> throw Stop(AccountProblem.Offline)
    }

    private fun problemOf(e: SyncResult.Error): AccountProblem = when {
        e.code == SyncErrorCode.WAIT -> AccountProblem.Wait(e.waitSeconds ?: 60)
        e.status == 429 -> AccountProblem.Busy
        e.code == SyncErrorCode.DENIED -> AccountProblem.Denied
        e.code == SyncErrorCode.TAKEN -> AccountProblem.Taken
        e.code == SyncErrorCode.SALT -> AccountProblem.Unfinished
        e.code == SyncErrorCode.FULL -> AccountProblem.Full
        e.code == SyncErrorCode.HAS_ACCOUNT -> AccountProblem.HasAccount
        e.revoked || e.code == SyncErrorCode.NO_ACCOUNT -> AccountProblem.NotSignedIn
        e.status >= 500 -> AccountProblem.Offline
        else -> AccountProblem.Unfinished.also { Log.w(TAG, "account call refused: ${e.status} ${e.code}") }
    }

    private suspend fun publish() {
        val a = try {
            keeper.current()
        } catch (e: CancellationException) {
            throw e
        } catch (e: AccountStoreUnavailable) {
            // Not "signed out": the file is there and will be read again on the next load.
            _state.value = AccountState.Unreadable
            return
        }
        val member = keeper.memberOf.value
        _state.value = when {
            // An old key: the phone is one of the account's devices that must sign in again to hold its key.
            a != null && a.stale -> AccountState.Member(a.name, oldKey = true)
            a != null -> AccountState.SignedIn(
                a.name, a.record?.on, a.recovery, a.expiresAt, a.mustSetPassword, a.passwordChangedElsewhere, a.setup,
                everywhereUnfinished = a.pendingKey != null,
            )
            member != null && store.space() != null -> AccountState.Member(member)
            else -> AccountState.SignedOut(linked = store.space() != null)
        }
    }

    companion object {
        private const val TAG = "StashAccount"
        private const val TYPE_PHONE = "phone"

        /**
         * Which wording of the listening choice the listener saw (design §6.2: stored with the answer). Change it whenever
         * the two tiles' words change (`account_share_*`, `account_private_*` in the settings strings).
         */
        const val RECORD_WORDING = "2026-11-29"

        /** An Argon2id run that takes longer than this is given up on (the slowest supported phone should need seconds). */
        const val DERIVE_LIMIT_MS = 90_000L

        private fun auth(id: LinkIdentity) = DeviceAuth(id.deviceId, id.token)
    }
}
