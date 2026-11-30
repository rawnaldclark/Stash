package com.stash.core.data.weblink.store

import com.stash.core.data.weblink.WebLinkRepository
import java.nio.ByteBuffer
import java.security.PrivateKey
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.StateFlow

/**
 * The link state couldn't be read just now (a Keystore or provider error, not a missing key). Callers keep the link and show
 * the problem; only a key that is definitely gone ([WebLinkStore.identity] returns null) unlinks.
 */
class LinkStoreUnavailable(cause: Throwable) : Exception("link state unreadable: ${cause.javaClass.simpleName}", cause)

/** This device as the sync service knows it: id, token and long-term P-256 key (sync-v1 §1). */
class LinkIdentity(
    val deviceId: String,
    val token: ByteArray,
    val devicePub: ByteArray,
    val devicePriv: PrivateKey,
    val name: String,
)

/**
 * The space this phone is in and its keys. [prevK] (of [prevEpoch]) and the [older] ones are kept after a rotation (sync-v1
 * §3.5), so labels, log batches and a snapshot still sealed under an old key stay readable. More than one: the server keeps
 * old-epoch batches for a device several rotations behind, and two rotations before a mirror run (Settings › remove two
 * devices) would otherwise turn a third device's unread batches into gaps no remaining device can close, freezing the log
 * behind `409 compact` for every device (audit A5). The newest [KEPT_EPOCHS] previous keys are kept.
 */
class LinkedSpace(
    val spaceId: String,
    val epoch: Int,
    val k: ByteArray,
    val prevEpoch: Int = 0,
    val prevK: ByteArray? = null,
    /** Keys of epochs before [prevEpoch], by epoch. */
    val older: Map<Int, ByteArray> = emptyMap(),
) {
    /** K of [e], when this phone holds it. */
    fun keyFor(e: Int): ByteArray? = when {
        e == epoch -> k
        e == prevEpoch && e > 0 -> prevK
        e > 0 -> older[e]
        else -> null
    }

    /** After a rotation to [next] at [nextEpoch]: the current key becomes the previous one, and the oldest beyond the bound go. */
    fun advanced(next: ByteArray, nextEpoch: Int): LinkedSpace {
        val kept = if (prevK != null && prevEpoch > 0) older + (prevEpoch to prevK) else older
        return LinkedSpace(spaceId, nextEpoch, next, epoch, k, kept.filterKeys { it < epoch && it >= nextEpoch - KEPT_EPOCHS })
    }

    /**
     * The keys of epochs before [e] go, never the current one's (sync-v1 §3.5: a device keeps the previous epoch's key "until a
     * snapshot under the new key lands"). The caller knows nothing left to read is sealed under them.
     */
    fun droppedBefore(e: Int): LinkedSpace {
        val floor = minOf(e, epoch)
        val keepPrev = prevK != null && prevEpoch > 0 && prevEpoch >= floor
        return LinkedSpace(
            spaceId, epoch, k,
            prevEpoch = if (keepPrev) prevEpoch else 0,
            prevK = if (keepPrev) prevK else null,
            older = older.filterKeys { it >= floor },
        )
    }

    /** How many keys of earlier epochs this phone holds besides the current one. */
    val earlierKeys: Int get() = (if (prevK != null && prevEpoch > 0) 1 else 0) + older.size

    /**
     * [prevK] and [older] as one blob, for a store that seals the previous key in one column: [prevK] alone while there are no
     * older ones (the format before them, so a store written then reads back the same), else [prevK] followed by a 4-byte
     * big-endian epoch and the key for each older one.
     */
    fun previousKeys(): ByteArray? {
        val p = prevK ?: return null
        if (older.isEmpty()) return p
        val buf = ByteBuffer.allocate(p.size + older.size * (4 + KEY_BYTES)).put(p)
        for ((e, key) in older.toSortedMap()) buf.putInt(e).put(key)
        return buf.array()
    }

    companion object {
        /**
         * How many previous keys are kept: the server keeps key envelopes for the last 32 epochs (sync-v1 §3.5), and the web and
         * the computer keep as many. Only a snapshot that landed under a newer key drops older ones ([droppedBefore]); a walk
         * across key changes ([advanced]) or this phone's own rotation drops nothing short of this bound, else two key changes
         * before anyone compacted would leave log entries no key here opens (review I2).
         */
        const val KEPT_EPOCHS = 32

        private const val KEY_BYTES = 32

        /** A [LinkedSpace] from its parts as a store keeps them; [previous] is what [previousKeys] wrote (or a lone old key). */
        fun of(spaceId: String, epoch: Int, k: ByteArray, prevEpoch: Int, previous: ByteArray?): LinkedSpace {
            if (previous == null || previous.size <= KEY_BYTES || (previous.size - KEY_BYTES) % (4 + KEY_BYTES) != 0) {
                return LinkedSpace(spaceId, epoch, k, prevEpoch, previous)
            }
            val buf = ByteBuffer.wrap(previous)
            val prev = ByteArray(KEY_BYTES).also { buf.get(it) }
            val older = HashMap<Int, ByteArray>()
            while (buf.hasRemaining()) {
                val e = buf.getInt()
                older[e] = ByteArray(KEY_BYTES).also { buf.get(it) }
            }
            return LinkedSpace(spaceId, epoch, k, prevEpoch, prev, older)
        }
    }
}

/**
 * What this phone notes beside its link that is no secret and no key: kept on disk with the link, gone with it ([WebLinkStore.wipe],
 * [WebLinkStore.createIdentity]), and only ever for [spaceId] (notes of another space count as none).
 *
 * @property removed devices this phone removed while the key was of [removedEpoch] (review M2). Marked before the removal's
 *   request goes: until the key moves on, their labels are still of the current epoch and would verify, so a service that
 *   went on listing one would have the new key sealed to it. A rotation never seals to one ([removedAt]) and removes it again
 *   first; once the key moves past [removedEpoch] their labels are of an older epoch, which never counts (sync-v1 §3.6).
 * @property account the Stash name of the account whose space this is, as the space last said (null: a plain link), signed
 *   in here or not (a phone added by a code). Kept on disk so a link that ends in a fresh process (a background run) is
 *   still said as a sign-out from that Stash, never "Unlinked from" a browser that did nothing (review M4).
 */
@kotlinx.serialization.Serializable
data class LinkNotes(
    val spaceId: String,
    val removed: Set<String> = emptySet(),
    val removedEpoch: Int = 0,
    val account: String? = null,
) {
    /** The devices removed here while the key is the one of [epoch]: none once the key moved on. */
    fun removedAt(epoch: Int): Set<String> = if (removedEpoch == epoch) removed else emptySet()
}

/** One verified member (sync-v1 §3.6): id, type, the name in its label, its pinned key, and this phone's nickname for it. */
data class RosterEntry(
    val deviceId: String,
    val type: String,
    val labelName: String,
    val pub: ByteArray,
    val nickname: String? = null,
) {
    val displayName: String get() = nickname?.takeIf { it.isNotBlank() } ?: labelName
}

/**
 * This phone's local link state (spec §4.4), decrypted on read and sealed on write. Never synced, never in a backup.
 * [AndroidWebLinkStore] keeps it in `stash_sync.db`; tests use an in-memory one.
 */
interface WebLinkStore {
    /** Null when there is none, or its device key is definitely gone. Throws [LinkStoreUnavailable] on a passing failure. */
    suspend fun identity(): LinkIdentity?

    /** This device's id and token without its key, for a last `DELETE …/devices/me` when the key is gone (null if unreadable). */
    suspend fun deviceToken(): Pair<String, ByteArray>? = null

    /** Makes this device's id, token and long-term key (the first link); replaces any earlier identity. */
    suspend fun createIdentity(name: String): LinkIdentity

    /** This phone's name in its label, after a rename. Also remembered apart from the link ([rememberedName]). */
    suspend fun setName(name: String)

    /**
     * The name this phone last went by in its label (the one the listener gave it, else its model), or null when it never had
     * one. Kept apart from the link: it outlives [wipe] (a sign-out, a "sign out everywhere" from another device, a deletion),
     * so a phone that joins again (a sign-in, a code, a new account) seals its label under that name, never its model again
     * ([nameForNewIdentity]). As the computer does, which keeps its device, name included, when its link ends. Never synced,
     * never in a backup (a backup restored on another phone must not bring this one's name). Null as well when it can't be
     * read just now: the model then stands in.
     */
    suspend fun rememberedName(): String? = null

    suspend fun space(): LinkedSpace?

    /** Joins (or updates) the space: id, epoch and keys. */
    suspend fun saveSpace(space: LinkedSpace)

    suspend fun roster(): List<RosterEntry>

    suspend fun saveRoster(entries: List<RosterEntry>)

    /**
     * Goes up each time the roster may have changed: saved ([saveRoster]), or gone with the rest ([wipe], [createIdentity]).
     * A reader that follows the roster (the remote, which needs a socket only while a browser is linked) re-reads [roster] on
     * each value. Every roster write goes through those three, so this is every change: a browser linked, renamed or removed,
     * a refresh or rotation that rewrote it, an unlink.
     */
    val rosterVersion: StateFlow<Long>

    /**
     * Unlinked: forgets the space, the roster, the identity and the device key. The library is never touched, and neither is
     * the phone's name ([rememberedName]), which is remembered here as it was.
     */
    suspend fun wipe()

    /**
     * The [LinkNotes] of the space this phone is in: empty ones when none were written for it, null when it is in no space.
     * Throws [LinkStoreUnavailable] when they can't be read just now.
     */
    suspend fun notes(): LinkNotes? = space()?.let { LinkNotes(it.spaceId) }

    /** Writes [notes] (only for the space this phone is in; others are dropped). Throws when they can't be kept. */
    suspend fun saveNotes(notes: LinkNotes) = Unit
}

/**
 * The name a new identity of this phone takes, for the label it seals when it joins (a sign-in, a code, a new account): the
 * name it went by before ([WebLinkStore.rememberedName]: a rename outlives a sign-out), else [model] ("Pixel 6"), else
 * "Phone". Cleaned as every label name is ([com.stash.core.data.weblink.WebLinkRepository.cleanName]). A remembered name that
 * can't be read just now never stops a join: the model stands in.
 */
suspend fun WebLinkStore.nameForNewIdentity(model: String): String {
    val kept = try {
        rememberedName()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
    return kept?.let(WebLinkRepository::cleanName) ?: WebLinkRepository.cleanName(model) ?: "Phone"
}
