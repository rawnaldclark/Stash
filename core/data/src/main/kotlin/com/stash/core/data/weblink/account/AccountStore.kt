package com.stash.core.data.weblink.account

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import com.stash.core.auth.crypto.TinkEncryptionManager
import com.stash.core.data.weblink.Base64Url
import com.stash.core.data.weblink.store.WebLinkStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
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
) {
    fun key(): AccountKey = AccountCrypto.accountKeyFromPkcs8(Base64Url.decode(pkcs8))

    /** Never the key: a record that ends up in a log line by accident says only whose it is. */
    override fun toString(): String = "LocalAccount(keyEpoch=$keyEpoch)"

    companion object {
        const val SETUP_RECORD = "record"
        const val SETUP_RECOVERY = "recovery"
    }
}

/** Where [LocalAccount] is kept. Tests use an in-memory one. */
interface AccountStore {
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
            try {
                json.decodeFromString(LocalAccount.serializer(), tink.decrypt(file.readFully()).decodeToString())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A seal that no longer opens (a restored or transferred phone) or a damaged file: signed out here.
                Log.w(TAG, "account state unreadable (${e.javaClass.simpleName})")
                null
            }
        }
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

    /** The stored account, or null when there is none or the phone is no longer in its space (then it is cleared). */
    suspend fun current(): LocalAccount? = lock.withLock { currentLocked() }

    private suspend fun currentLocked(): LocalAccount? {
        if (!loaded) {
            cached = files.load()
            loaded = true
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
        if (a.spaceId != spaceId || a.keyEpoch != keyEpoch) return null
        return try {
            a.key()
        } catch (e: Exception) {
            null
        }
    }

    override suspend fun spaceSeen(spaceId: String, account: SpaceAccount?) {
        _memberOf.value = account?.name
        if (account == null) return
        update { a ->
            when {
                a.spaceId != spaceId -> a
                a.pwSeenAt == 0L -> a.copy(pwSeenAt = account.pwChangedAt)
                account.pwChangedAt > a.pwSeenAt -> a.copy(pwSeenAt = account.pwChangedAt, passwordChangedElsewhere = true)
                else -> a
            }
        }
    }

    override suspend fun forget(): Unit = lock.withLock {
        files.clear()
        cached = null
        loaded = true
        _local.value = null
        _memberOf.value = null
    }
}
