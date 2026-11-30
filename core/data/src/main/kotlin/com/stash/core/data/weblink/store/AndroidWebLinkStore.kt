package com.stash.core.data.weblink.store

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Log
import com.stash.core.auth.crypto.TinkEncryptionManager
import com.stash.core.data.weblink.SyncCrypto
import com.stash.core.data.weblink.WebLinkIds
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileNotFoundException
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.PrivateKey
import java.security.UnrecoverableKeyException
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * [WebLinkStore] in `stash_sync.db`. Secrets (the token, the space keys, a software device key) are sealed with the app's Tink
 * keyset, whose master key is in the Android Keystore. The long-term device key is an Android Keystore `PURPOSE_AGREE_KEY`
 * key on API 31+ (ECDH inside the Keystore; the private key never leaves it), otherwise a software P-256 key kept sealed
 * (spec §5, sync-v1 §1). Its [LinkNotes] (no secret) are a small file beside it in `no_backup/`, gone with the link.
 */
@Singleton
class AndroidWebLinkStore @Inject constructor(
    private val db: SyncDatabase,
    private val tink: TinkEncryptionManager,
    @ApplicationContext context: Context,
) : WebLinkStore {
    private val dao get() = db.dao()
    private val lock = Mutex()

    /**
     * [LinkNotes], written whole each time (plain JSON: device ids and names, no secret), apart from the database so no schema
     * changes and an older build that opens the database finds nothing it doesn't know. Excluded from backup and device
     * transfer with the rest of the link's state (`res/xml/data_extraction_rules.xml`).
     */
    private val notesFile = AtomicFile(File(context.noBackupFilesDir, NOTES_FILE))

    /**
     * The phone's name as it last was in its label ([rememberedName]): plain text beside the notes in `no_backup/`, never
     * deleted with the link (a sign-out, a "sign out everywhere", a deletion), so a later join keeps the name it was given.
     */
    private val nameFile = AtomicFile(File(context.noBackupFilesDir, NAME_FILE))
    private val _rosterVersion = MutableStateFlow(0L)

    override val rosterVersion: StateFlow<Long> = _rosterVersion.asStateFlow()

    override suspend fun identity(): LinkIdentity? = lock.withLock {
        val row = dao.space() ?: return null
        val priv = readKey { row.deviceKeyWrapped?.let { softwareKey(tink.decrypt(it)) } ?: keystoreKey() } ?: return null
        val token = readKey { tink.decrypt(row.tokenSealed) } ?: return null
        LinkIdentity(row.deviceId, token, row.devicePub, priv, row.deviceName)
    }

    override suspend fun deviceToken(): Pair<String, ByteArray>? = lock.withLock {
        val row = dao.space() ?: return null
        runCatching { row.deviceId to tink.decrypt(row.tokenSealed) }.getOrNull()
    }

    /**
     * Tells a key that is definitely gone (null: no Keystore entry, an unrecoverable entry, a seal that no longer opens, such as
     * after a device-to-device transfer) from a passing Keystore or provider failure ([LinkStoreUnavailable]): only the first
     * unlinks this phone.
     */
    private inline fun <T> readKey(read: () -> T?): T? = try {
        read()
    } catch (e: UnrecoverableKeyException) {
        Log.w(TAG, "device key gone (${e.javaClass.simpleName})")
        null
    } catch (e: GeneralSecurityException) {
        if (e is KeyStoreException) throw LinkStoreUnavailable(e)
        Log.w(TAG, "sealed link state no longer opens (${e.javaClass.simpleName})")
        null
    } catch (e: Exception) {
        Log.w(TAG, "link state unreadable for now (${e.javaClass.simpleName})")
        throw LinkStoreUnavailable(e)
    }

    override suspend fun createIdentity(name: String): LinkIdentity = lock.withLock {
        val deviceId = WebLinkIds.newDeviceId()
        val token = SyncCrypto.randomBytes(32)
        val (pub, priv, wrapped) = newDeviceKey()
        dao.wipe()
        deleteNotes()
        _rosterVersion.update { it + 1 }
        dao.putSpace(
            SyncSpaceEntity(
                deviceId = deviceId,
                tokenSealed = tink.encrypt(token),
                devicePub = pub,
                deviceKeyWrapped = wrapped?.let(tink::encrypt),
                deviceName = name,
            ),
        )
        LinkIdentity(deviceId, token, pub, priv, name)
    }

    override suspend fun setName(name: String): Unit = lock.withLock {
        val row = dao.space() ?: return@withLock
        dao.putSpace(row.copy(deviceName = name))
        rememberName(name)
    }

    override suspend fun rememberedName(): String? = lock.withLock {
        withContext(Dispatchers.IO) {
            try {
                nameFile.readFully().decodeToString().takeIf { it.isNotBlank() }
            } catch (e: FileNotFoundException) {
                null
            } catch (e: java.io.IOException) {
                Log.w(TAG, "the phone's remembered name is unreadable for now (${e.javaClass.simpleName})")
                null
            }
        }
    }

    /**
     * Keeps [name] as the phone's name apart from the link ([rememberedName]). Best effort: the link's own state never waits
     * on it, and a write that fails leaves the name remembered before (at worst a later join is named as the phone was then).
     * The caller holds [lock].
     */
    private suspend fun rememberName(name: String) = withContext(Dispatchers.IO) {
        try {
            nameFile.baseFile.parentFile?.mkdirs()
            val out = nameFile.startWrite()
            try {
                out.write(name.encodeToByteArray())
                nameFile.finishWrite(out)
            } catch (e: java.io.IOException) {
                nameFile.failWrite(out)
                throw e
            }
        } catch (e: java.io.IOException) {
            Log.w(TAG, "couldn't remember the phone's name (${e.javaClass.simpleName})")
        }
    }

    override suspend fun space(): LinkedSpace? = lock.withLock {
        val row = dao.space() ?: return null
        val id = row.spaceId ?: return null
        val k = row.keySealed?.let { readKey { tink.decrypt(it) } } ?: return null
        LinkedSpace.of(id, row.epoch, k, row.prevEpoch, row.prevKeySealed?.let { readKey { tink.decrypt(it) } })
    }

    override suspend fun saveSpace(space: LinkedSpace): Unit = lock.withLock {
        val row = dao.space() ?: error("no identity")
        dao.putSpace(
            row.copy(
                spaceId = space.spaceId,
                epoch = space.epoch,
                keySealed = tink.encrypt(space.k),
                prevEpoch = space.prevEpoch,
                // The previous key and the older ones kept, in the one sealed column (no schema change).
                prevKeySealed = space.previousKeys()?.let(tink::encrypt),
                linkedAt = if (row.spaceId == space.spaceId) row.linkedAt else System.currentTimeMillis(),
            ),
        )
    }

    override suspend fun roster(): List<RosterEntry> = lock.withLock {
        dao.roster().map { RosterEntry(it.deviceId, it.type, it.labelName, it.pub, it.nickname) }
    }

    override suspend fun saveRoster(entries: List<RosterEntry>): Unit = lock.withLock {
        dao.replaceRoster(entries.map { SyncRosterEntity(it.deviceId, it.type, it.labelName, it.pub, it.nickname) })
        _rosterVersion.update { it + 1 }
    }

    override suspend fun wipe(): Unit = lock.withLock {
        // The phone's name outlives the link (a rename made by a build from before it was remembered apart is taken up here).
        dao.space()?.deviceName?.takeIf { it.isNotBlank() }?.let { rememberName(it) }
        dao.wipe()
        deleteNotes()
        _rosterVersion.update { it + 1 }
        try {
            KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.deleteEntry(KEY_ALIAS)
        } catch (e: Exception) {
            Log.w(TAG, "couldn't delete the device key (${e.javaClass.simpleName})")
        }
    }

    // -------------------------------------------------------------------------------------------- notes

    override suspend fun notes(): LinkNotes? = lock.withLock {
        val spaceId = dao.space()?.spaceId ?: return null
        val text = withContext(Dispatchers.IO) {
            try {
                notesFile.readFully().decodeToString()
            } catch (e: FileNotFoundException) {
                null
            } catch (e: java.io.IOException) {
                throw LinkStoreUnavailable(e)
            }
        }
        // Damaged (it can't be: written whole, through a temp file) reads as none: at worst a removal is marked again.
        val kept = text?.let { t -> runCatching { notesJson.decodeFromString(LinkNotes.serializer(), t) }.getOrNull() }
        kept?.takeIf { it.spaceId == spaceId } ?: LinkNotes(spaceId)
    }

    override suspend fun saveNotes(notes: LinkNotes): Unit = lock.withLock {
        if (dao.space()?.spaceId != notes.spaceId) return@withLock
        val bytes = notesJson.encodeToString(LinkNotes.serializer(), notes).encodeToByteArray()
        withContext(Dispatchers.IO) {
            notesFile.baseFile.parentFile?.mkdirs()
            val out = notesFile.startWrite()
            try {
                out.write(bytes)
                notesFile.finishWrite(out)
            } catch (e: Exception) {
                notesFile.failWrite(out)
                throw e
            }
        }
    }

    private suspend fun deleteNotes() = withContext(Dispatchers.IO) {
        try {
            notesFile.delete()
        } catch (e: Exception) {
            // Notes of another space are never read as this one's ([notes] checks the space id).
            Log.w(TAG, "couldn't delete the link's notes (${e.javaClass.simpleName})")
        }
    }

    // -------------------------------------------------------------------------------------------- device key

    private fun newDeviceKey(): Triple<ByteArray, PrivateKey, ByteArray?> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
                gen.initialize(
                    KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_AGREE_KEY)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .build(),
                )
                val pair = gen.generateKeyPair()
                return Triple(SyncCrypto.rawPublicKey(pair.public as ECPublicKey), pair.private, null)
            } catch (e: Exception) {
                // Some Keystores refuse agreement keys; a sealed software key is the spec's pre-31 path anyway.
                Log.w(TAG, "Keystore agreement key unavailable (${e.javaClass.simpleName}); using a sealed software key")
            }
        }
        val pair = SyncCrypto.newKeyPair()
        return Triple(SyncCrypto.rawPublicKey(pair.public as ECPublicKey), pair.private, pair.private.encoded)
    }

    private fun keystoreKey(): PrivateKey? =
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.getKey(KEY_ALIAS, null) as? PrivateKey

    private fun softwareKey(pkcs8: ByteArray): PrivateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8))

    private companion object {
        const val TAG = "WebLinkStore"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "stash_sync_device_key"
        const val NOTES_FILE = "stash_link_notes.json"
        const val NAME_FILE = "stash_device_name.txt"
        val notesJson = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    }
}
