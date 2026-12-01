package com.stash.core.data.weblink.account

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import com.stash.core.auth.crypto.TinkEncryptionManager
import com.stash.core.data.weblink.Base64Url
import com.stash.core.data.weblink.store.WebLinkStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStoreException
import java.security.UnrecoverableKeyException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What this phone keeps of the account it is signed in to. [pkcs8] is the account's private key: a secret, kept only
 * inside the sealed file ([FileAccountStore]) and never logged. The password, the keys derived from it and the recovery
 * code are not kept at all.
 *
 * @property spaceId the account's space: this record means something only while the phone is in that space.
 * @property keyEpoch which account key pair [pub] / [pkcs8] is (it moves with "sign out everywhere").
 * @property pwSeenAt the space's `pwChangedAt` this phone last saw; 0: take the next one seen without a notice.
 * @property passwordChangedElsewhere another device changed the password since: shown once, then cleared.
 * @property mustSetPassword signed in with the recovery code: a new password comes before anything else.
 * @property setup a sign-up's steps still owed on this phone: [SETUP_RECORD], then [SETUP_RECOVERY]; null when done.
 * @property pendingKey a "sign out everywhere" was sent and its answer never read: the new key pair it carries. From the
 *   moment the request leaves, the server may hold that key and nothing else would, so it is kept here first and becomes
 *   [pub] / [pkcs8] when the answer comes or the space names a later [keyEpoch] ([AccountKeeper.spaceSeen]).
 * @property stale the space names another account key than [keyEpoch] and no [pendingKey] explains it: this phone's key is
 *   old. It still syncs, but must not seal anything to the account (a rotation, a vault); signing in again gives it the new key.
 * @property ending this phone asked to end its own link ([OwnEnding]: its sign-out, or the account's deletion) and heard no
 *   answer: if the link ends before one comes, that ending is this phone's own, said as such, never as another device's
 *   (review C5). Gone with the link. A sign-out's goes once a read of the space shows this phone still in it (the request
 *   never landed); a deletion's only once an account route answers (review M3): the account there, it never landed; gone
 *   (`no_account`), it did, and the link ends as that deletion. A link that ends before either says only what is sure.
 */
@Serializable
data class LocalAccount(
    val name: String,
    val spaceId: String,
    val keyEpoch: Int,
    val pub: String,
    val pkcs8: String,
    val pwSeenAt: Long = 0,
    val passwordChangedElsewhere: Boolean = false,
    val mustSetPassword: Boolean = false,
    val record: AccountRecord? = null,
    val recovery: Boolean = false,
    val expiresAt: Long = 0,
    val setup: String? = null,
    val pendingKey: PendingKey? = null,
    val stale: Boolean = false,
    val ending: OwnEnding? = null,
) {
    fun key(): AccountKey = AccountCrypto.accountKeyFromPkcs8(Base64Url.decode(pkcs8))

    /**
     * This record once the server holds [pub] / [pkcs8] as key pair [keyEpoch]: a "sign out everywhere" went through. It
     * was sent with no recovery code, it set the password (at [pwChangedAt]) from this phone, and every other device is out.
     */
    fun withNewKey(pub: String, pkcs8: String, keyEpoch: Int, pwChangedAt: Long): LocalAccount = copy(
        keyEpoch = keyEpoch, pub = pub, pkcs8 = pkcs8, pendingKey = null, stale = false,
        recovery = false, pwSeenAt = pwChangedAt, passwordChangedElsewhere = false, mustSetPassword = false,
    )

    /** Never the key: a record that ends up in a log line by accident says only whose it is. */
    override fun toString(): String = "LocalAccount(keyEpoch=$keyEpoch, pending=${pendingKey != null}, stale=$stale)"

    companion object {
        const val SETUP_RECORD = "record"
        const val SETUP_RECOVERY = "recovery"
    }
}

/** This phone ending its own link: "Sign out of this phone", or "Delete account". */
@Serializable
enum class OwnEnding { SIGN_OUT, DELETE }

/**
 * The key pair a "sign out everywhere" carries, kept while its answer is outstanding ([LocalAccount.pendingKey]).
 *
 * @property forEpoch the account key epoch this phone held when it sent it: the server's next one (or a later one, after a
 *   retry that landed again) is this key.
 */
@Serializable
data class PendingKey(
    val pub: String,
    val pkcs8: String,
    val forEpoch: Int,
    /** A try with this key went unanswered (it may have landed), so a later refusal does not drop it. */
    val unanswered: Boolean = false,
) {
    fun key(): AccountKey = AccountCrypto.accountKeyFromPkcs8(Base64Url.decode(pkcs8))

    /** Never the key. */
    override fun toString(): String = "PendingKey(forEpoch=$forEpoch)"
}

/**
 * The account's sealed file couldn't be read just now (a Keystore or provider error, an I/O error), as opposed to a seal that
 * no longer opens. The phone is then neither signed in nor out: callers keep what they had and read again next time, as the
 * link's own store does ([com.stash.core.data.weblink.store.LinkStoreUnavailable]).
 */
class AccountStoreUnavailable(cause: Throwable) : Exception("account state unreadable: ${cause.javaClass.simpleName}", cause)

/** Where [LocalAccount] is kept. Tests use an in-memory one. */
interface AccountStore {
    /** Null when there is none, or its seal no longer opens. Throws [AccountStoreUnavailable] on a passing failure. */
    suspend fun load(): LocalAccount?
    suspend fun save(account: LocalAccount)
    suspend fun clear()
}

/**
 * [AccountStore] as one file in `no_backup/`, sealed whole with the app's Tink keyset (its master key is in the Android
 * Keystore), as the link's token and space keys are. Not a database: nothing to migrate, and the main library database is
 * untouched. Excluded from cloud backup and device transfer with the rest of the link's state
 * (`res/xml/data_extraction_rules.xml`): its seal is bound to this phone's Keystore.
 */
@Singleton
class FileAccountStore @Inject constructor(
    @ApplicationContext context: Context,
    private val tink: TinkEncryptionManager,
) : AccountStore {
    private val file = AtomicFile(File(context.noBackupFilesDir, FILE_NAME))
    private val lock = Mutex()

    override suspend fun load(): LocalAccount? = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!file.baseFile.exists()) return@withLock null
            val text = open(file)?.decodeToString() ?: return@withLock null
            try {
                json.decodeFromString(LocalAccount.serializer(), text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                // It opened, so the seal is fine, and what is inside isn't an account record: damaged for good, signed out here.
                // (kotlinx.serialization's SerializationException is an IllegalArgumentException.)
                Log.w(TAG, "account state damaged (${e.javaClass.simpleName})")
                null
            }
        }
    }

    /**
     * The file's bytes, unsealed. Null: the seal no longer opens (a restored or transferred phone, a keyset Tink had to start
     * again), which is final. Throws [AccountStoreUnavailable] when the Keystore or the disk fails for the moment: the same
     * line the link's store draws (`AndroidWebLinkStore.readKey`).
     */
    private fun open(file: AtomicFile): ByteArray? = try {
        tink.decrypt(file.readFully())
    } catch (e: CancellationException) {
        throw e
    } catch (e: UnrecoverableKeyException) {
        Log.w(TAG, "account key gone (${e.javaClass.simpleName})")
        null
    } catch (e: GeneralSecurityException) {
        if (e is KeyStoreException) throw AccountStoreUnavailable(e)
        Log.w(TAG, "sealed account state no longer opens (${e.javaClass.simpleName})")
        null
    } catch (e: Exception) {
        Log.w(TAG, "account state unreadable for now (${e.javaClass.simpleName})")
        throw AccountStoreUnavailable(e)
    }

    override suspend fun save(account: LocalAccount): Unit = withContext(Dispatchers.IO) {
        lock.withLock {
            val sealed = tink.encrypt(json.encodeToString(LocalAccount.serializer(), account).encodeToByteArray())
            file.baseFile.parentFile?.mkdirs()
            val out = file.startWrite()
            try {
                out.write(sealed)
                file.finishWrite(out)
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
        }
    }

    override suspend fun clear(): Unit = withContext(Dispatchers.IO) { lock.withLock { file.delete() } }

    companion object {
        const val FILE_NAME = "stash_account.bin"
        private const val TAG = "AccountStore"
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }
    }
}

/**
 * What the link's own code needs of the account ([com.stash.core.data.weblink.WebLinkRepository] rotates the key and reads
 * the space; it must not depend on the account service above it).
 */
interface AccountKeys {
    /** The account's key pair when this phone holds the one the space names ([keyEpoch]); null: it can't seal to the account. */
    suspend fun keyFor(spaceId: String, keyEpoch: Int): AccountKey?

    /** The space was read: [account] is what it says of its account (null: a plain link). */
    suspend fun spaceSeen(spaceId: String, account: SpaceAccount?)

    /** This phone left its space, or was removed from it: the account's state goes with the link's. */
    suspend fun forget()

    /**
     * This phone is about to end its own link ([ending]), or heard its request refused and nothing ended (null: back to
     * none). The caller holds the link's lock through the request it marks. Nothing without an account.
     */
    suspend fun markEnding(ending: OwnEnding?) {}

    /** This phone's own ending whose answer it never got ([markEnding]), or null. */
    suspend fun ending(): OwnEnding? = null

    /** This phone is in an account's space: signed in here, or added to it by a code (as the space last said). */
    suspend fun inAccount(): Boolean = false

    /** No accounts: what a build with the flag off, and every test of the plain link, uses. */
    object None : AccountKeys {
        override suspend fun keyFor(spaceId: String, keyEpoch: Int): AccountKey? = null
        override suspend fun spaceSeen(spaceId: String, account: SpaceAccount?) = Unit
        override suspend fun forget() = Unit
    }
}

/**
 * The account's state on this phone, held for the link's code and the account service: the stored record (valid only while
 * the phone is in the account's space), and what the space last said of its account.
 */
@Singleton
class AccountKeeper @Inject constructor(
    private val files: AccountStore,
    private val link: WebLinkStore,
) : AccountKeys {
    private val lock = Mutex()
    private var loaded = false
    private var cached: LocalAccount? = null

    private val _local = MutableStateFlow<LocalAccount?>(null)

    /** The account this phone is signed in to, as last read or written. */
    val local: StateFlow<LocalAccount?> = _local.asStateFlow()

    private val _memberOf = MutableStateFlow<String?>(null)

    /** The Stash name of the account whose space this phone is in, signed in here or not (a phone added by a code). */
    val memberOf: StateFlow<String?> = _memberOf.asStateFlow()

    /**
     * The stored account, or null when there is none or the phone is no longer in its space (then it is cleared). Throws
     * [AccountStoreUnavailable] when the file can't be read just now; nothing is cached then, so the next call reads again.
     */
    suspend fun current(): LocalAccount? = lock.withLock { currentLocked() }

    private suspend fun currentLocked(): LocalAccount? {
        if (!loaded) {
            // A passing failure throws before `loaded` is set: "unreadable" is never remembered as "no account".
            cached = files.load()
            loaded = true
            // A fresh process: the space's account as kept with the link, until a read of the space says (review M4).
            if (_memberOf.value == null) _memberOf.value = notedAccount()
        }
        val a = cached
        if (a != null) {
            val spaceId = try {
                link.space()?.spaceId
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                a.spaceId // the link's store can't be read just now: keep what we have
            }
            if (spaceId != a.spaceId) {
                files.clear()
                cached = null
            }
        }
        _local.value = cached
        return cached
    }

    suspend fun save(account: LocalAccount): Unit = lock.withLock {
        files.save(account)
        cached = account
        loaded = true
        _local.value = account
        _memberOf.value = account.name
    }

    /** Changes the stored account, when there is one. */
    suspend fun update(change: (LocalAccount) -> LocalAccount): LocalAccount? = lock.withLock {
        val a = currentLocked() ?: return@withLock null
        val next = change(a)
        if (next != a) {
            files.save(next)
            cached = next
            _local.value = next
        }
        next
    }

    override suspend fun keyFor(spaceId: String, keyEpoch: Int): AccountKey? {
        val a = current() ?: return null
        // An old key ([LocalAccount.stale]) never seals: a rotation the account can't open would lock every sign-in out.
        if (a.spaceId != spaceId || a.stale || a.keyEpoch != keyEpoch) return null
        return try {
            a.key()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * The space said which account key it names ([SpaceAccount.keyEpoch]) and when the password last changed. Only the
     * space's word moves the key: it changes only with "sign out everywhere", whose space half removes every device but the
     * one that asked. So a later epoch seen by a phone still in the space is this phone's own reset, and its [LocalAccount.pendingKey]
     * is the key; with none waiting, this phone's key is old ([LocalAccount.stale]). A file that can't be read just now is
     * left for the next read (the link's refresh doesn't fail over it).
     */
    override suspend fun markEnding(ending: OwnEnding?) {
        update { it.copy(ending = ending) }
    }

    override suspend fun ending(): OwnEnding? = current()?.ending

    /**
     * In memory ([memberOf]), else as kept with the link on disk ([LinkNotes.account]: a fresh process, such as a background
     * run, has read no space yet), else signed in here (review M4).
     */
    override suspend fun inAccount(): Boolean = _memberOf.value != null || notedAccount() != null || current() != null

    /** The space's account name kept with the link, or null (none, or not readable just now). */
    private suspend fun notedAccount(): String? = try {
        link.notes()?.account
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** Keeps [name] as the account of space [spaceId] with the link on disk, when it changed. A failure is tried at the next read. */
    private suspend fun noteAccount(spaceId: String, name: String?) {
        try {
            val notes = link.notes()?.takeIf { it.spaceId == spaceId } ?: return
            if (notes.account != name) link.saveNotes(notes.copy(account = name))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "the space's account is noted next time (${e.javaClass.simpleName})")
        }
    }

    override suspend fun spaceSeen(spaceId: String, account: SpaceAccount?) {
        _memberOf.value = account?.name
        noteAccount(spaceId, account?.name)
        if (account == null) return
        try {
            // Read as a member, under the link's lock (after any request of this phone's own that is marked): a sign-out of its
            // own still waiting for its answer never landed (review C5). A deletion's mark stays: the service deletes the
            // account before the space, so one that stopped half way leaves the space answering as a member. Only an account
            // route can say (WebLinkRepository.confirmDelete, review M3).
            update { a -> if (a.spaceId != spaceId) a else seen(a, account).let { if (it.ending == OwnEnding.SIGN_OUT) it.copy(ending = null) else it } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: AccountStoreUnavailable) {
            Log.w(TAG, "account state unreadable: the space's account is looked at next time")
        }
    }

    /**
     * The account's own word on when the password last changed (`GET /v1/account`): only the notice. Its key epoch is not
     * the space's, and is never taken as it (the account's moves first, a "sign out everywhere" then reaches the space).
     */
    suspend fun passwordSeen(spaceId: String, pwChangedAt: Long) {
        update { a -> if (a.spaceId != spaceId) a else noticed(a, pwChangedAt) }
    }

    override suspend fun forget(): Unit = lock.withLock {
        files.clear()
        cached = null
        loaded = true
        _local.value = null
        _memberOf.value = null
    }

    internal companion object {
        private const val TAG = "AccountKeeper"

        /** [a] after its space said [account]: the key first (taken up, or found old), then the password's notice. */
        fun seen(a: LocalAccount, account: SpaceAccount): LocalAccount {
            val waiting = a.pendingKey
            return when {
                account.keyEpoch == a.keyEpoch -> noticed(a, account.pwChangedAt)
                // This phone's own "sign out everywhere", whose answer it never read: the key it kept is the account's now.
                waiting != null && account.keyEpoch > waiting.forEpoch ->
                    a.withNewKey(waiting.pub, waiting.pkcs8, account.keyEpoch, account.pwChangedAt)
                else -> noticed(a.copy(stale = true), account.pwChangedAt)
            }
        }

        /** "Password changed on another device", once, for a time later than this phone last saw (0: taken without one). */
        fun noticed(a: LocalAccount, pwChangedAt: Long): LocalAccount = when {
            a.pwSeenAt == 0L -> a.copy(pwSeenAt = pwChangedAt)
            pwChangedAt > a.pwSeenAt -> a.copy(pwSeenAt = pwChangedAt, passwordChangedElsewhere = true)
            else -> a
        }
    }
}
