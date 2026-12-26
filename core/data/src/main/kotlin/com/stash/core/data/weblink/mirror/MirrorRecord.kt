@file:UseSerializers(WireSongSerializer::class, HlcSerializer::class)

package com.stash.core.data.weblink.mirror

import android.content.Context
import android.util.AtomicFile
import com.stash.core.data.db.LibrarySwaps
import com.stash.core.data.weblink.handoff.HandoffWire
import com.stash.core.data.weblink.handoff.WireSong
import com.stash.core.data.weblink.merge.Follow
import com.stash.core.data.weblink.merge.LikeOrigins
import com.stash.core.data.weblink.merge.LikeState
import com.stash.core.model.weblink.Hlc
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream

/** A wire song kept as the wire writes it, read back with the wire's reader. */
object WireSongSerializer : KSerializer<WireSong> {
    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor

    override fun serialize(encoder: Encoder, value: WireSong) =
        (encoder as JsonEncoder).encodeJsonElement(HandoffWire.songJson(value))

    override fun deserialize(decoder: Decoder): WireSong {
        val e: JsonElement = (decoder as JsonDecoder).decodeJsonElement()
        val song = HandoffWire.readSong(e) ?: WireSong("?", "?")
        val seen = shared.get() ?: return song
        return seen.getOrPut(song) { song }
    }

    private val shared = ThreadLocal<HashMap<WireSong, WireSong>>()

    /**
     * What [read] decodes holds each song once. A record names a mirrored playlist's songs in the view, in the base and in the
     * bases before it: read back as songs of their own, a library of 700 playlists took most of an app's memory.
     */
    internal fun <T> sharing(read: () -> T): T {
        shared.set(HashMap())
        try {
            return read()
        } finally {
            shared.remove()
        }
    }
}

/** `[wall, counter, device]`, as on the wire. */
object HlcSerializer : KSerializer<Hlc> {
    override val descriptor: SerialDescriptor = JsonArray.serializer().descriptor

    override fun serialize(encoder: Encoder, value: Hlc) = (encoder as JsonEncoder).encodeJsonElement(MirrorWire.hlcJson(value))

    override fun deserialize(decoder: Decoder): Hlc =
        MirrorWire.readHlc((decoder as JsonDecoder).decodeJsonElement()) ?: Hlc(0, 0, "d_unknown0")
}

/** The services noted on a like ([BaseLike.listed]), read back as one of the few lists there are ([LikeOrigins.services]). */
object ServicesSerializer : KSerializer<List<String>> {
    private val names = ListSerializer(String.serializer())
    override val descriptor: SerialDescriptor = names.descriptor

    override fun serialize(encoder: Encoder, value: List<String>) = names.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): List<String> = LikeOrigins.services(names.deserialize(decoder))
}

@Serializable
data class FollowRec(val id: String, val version: Int) {
    fun follow() = Follow(id, version)

    companion object {
        fun of(f: Follow?) = f?.let { FollowRec(it.id, it.version) }
    }
}

// ---------------------------------------------------------------------------------------------- the view of the space

/**
 * One like in the view: last writer wins by [at]; [seq] is the log position that last set it (snapshot records: its `uptoSeq`).
 * [likedOn]: where it was made (sync-v1 §7.1), only on a like; null unknown (also every record saved before the field).
 */
@Serializable
data class ViewLike(
    val s: WireSong,
    override val on: Boolean,
    override val at: Hlc,
    val seq: Long,
    override val likedOn: List<String>? = null,
) : LikeState

/** One play in the view, with the device that played it. */
@Serializable
data class ViewPlay(val s: WireSong, val playedAt: Long, val device: String, val seq: Long)

/** A mirrored playlist's last version in the log ([items] null: deleted everywhere). */
@Serializable
data class ViewPl(
    val name: String,
    val items: List<WireSong>?,
    val follow: FollowRec? = null,
    val ro: Boolean = false,
    val at: Hlc,
    val hash: String,
    val seq: Long,
)

/**
 * The space as this phone has read it (sync-v1 §5.4, §7; the web's `mirror-view.ts`): every like, play and mirrored playlist any
 * device put in the log, whatever this phone mirrors itself. A snapshot is written from it; a first merge compares with it.
 * [joined] holds `"<kind>|<since>|<device>"` for every `joined` mark read.
 */
@Serializable
data class SpaceView(
    val likes: List<ViewLike> = emptyList(),
    val plays: List<ViewPlay> = emptyList(),
    val clearedBefore: Long = 0,
    val playlists: Map<String, ViewPl> = emptyMap(),
    val joined: List<String> = emptyList(),
    /** The log position of the clear that set [clearedBefore] (a snapshot's counts as its `uptoSeq`), for `since` (review S8). */
    val clearedSeq: Long = 0,
)

// ---------------------------------------------------------------------------------------------- what this phone keeps

/**
 * A like this phone last agreed on with the space; [likedOn] as in [ViewLike].
 *
 * [listed], only on a like: the services whose Liked Songs list on this phone has held the song. Those alone may this phone take back
 * from it (sync-v1 §7.1 rule 7): a like its own list never had is another phone's word, however empty or half filled that list is.
 * This phone's own note: it goes into no op, no view and no snapshot. Null: saved by a version before the note (up to 0.9.128); the
 * next run notes it before it compares anything.
 */
@Serializable
data class BaseLike(
    val s: WireSong,
    override val on: Boolean,
    override val at: Hlc,
    override val likedOn: List<String>? = null,
    @Serializable(with = ServicesSerializer::class) val listed: List<String>? = null,
) : LikeState

/**
 * The plays base: this phone's own plays the space has. A play that started before [floor] counts as in the base (the newest
 * 5,000 go on a first merge; after a push the floor moves up to two days ago), so [ids] stays small however long History is.
 */
@Serializable
data class BasePlays(
    val floor: Long = 0,
    val ids: Set<String> = emptySet(),
    val clearedBefore: Long = 0,
    /**
     * The oldest of this phone's own plays the mirror ever covered (the first merge's floor; never moves up). A "Clear on all
     * your devices" from another device clears this phone's own plays from here on (Phase 6 review S3).
     */
    val coveredFrom: Long = 0,
)

/** A mirrored playlist's version this phone last agreed on, with its hash. */
@Serializable
data class BasePl(
    val name: String,
    val items: List<WireSong>?,
    val follow: FollowRec? = null,
    val ro: Boolean = false,
    val at: Hlc,
    val hash: String,
)

/** The first-merge question for likes (spec §2.4): counts here and there, and whether this phone only receives. */
@Serializable
data class LikesQuestion(
    val oneWay: Boolean,
    val here: Int,
    val there: Int,
    val both: Int,
    val combined: Int,
    /** "Chrome on Windows", or "your browsers". */
    val thereName: String,
    val since: Long,
    /** Likes here only through Spotify / YouTube Music and not there: a "use the browser's" can't remove those. */
    val externalHere: Int = 0,
    /** Asked again: the likes changed after the listener answered (R-N2). */
    val changedSinceAnswer: Boolean = false,
)

@Serializable
data class LikesAnswer(
    val since: Long,
    val choice: FirstMergeChoice,
    /** The counts the listener answered (sync-v1 §7.4): the answer applies only while they still hold (review S11). */
    val here: Int = -1,
    val there: Int = -1,
    val both: Int = -1,
)

/**
 * A song of a mirrored playlist this phone couldn't hold (no row for it, or a repeat the library keeps once): carried in every
 * version this phone sends, in its place, so it is never sent back as removed (Phase 6 review B2). [heldBefore]: how many held
 * songs come before it; [after]: the held song right before it as this phone lists it (null: at the start).
 */
@Serializable
data class Ghost(val s: WireSong, val heldBefore: Int, val after: WireSong? = null, val heldOf: Int = 0)

/** The first-merge answers: keep both, take the browsers' (`THEIRS`), or this phone's (`MINE`). */
enum class FirstMergeChoice { COMBINE, THEIRS, MINE }

@Serializable
data class PendingMark(val kind: Kind, val since: Long)

/**
 * A mirrored playlist here: its local playlist and, for a copy of a followed shared mix, the follow it mirrors. [sent]: this phone
 * sent a version of its own, so a copy of a list here is the listener's from then on, whoever changed it last (#1110). Also when it
 * may have: one found here again at a first merge doesn't say.
 */
@Serializable
data class MappedPl(val localId: Long, val follow: FollowRec? = null, val sent: Boolean = false)

@Serializable
data class ClockSample(val sent: Long, val received: Long, val serverTime: Long)

/**
 * Everything this phone keeps for the mirror (spec §4.4): never synced, never in a backup (it lives in `no_backup/`, and
 * `data_extraction_rules.xml` excludes it), and it goes with the link. [configJson] is the newest settings applied (never an
 * older one: no rollback); [joined] maps a kind to the `since` this phone joined it under.
 */
@Serializable
data class MirrorRecord(
    val v: Int = 1,
    val spaceId: String,
    var seen: Long = 0,
    var snapUpto: Long = 0,
    /**
     * The epoch whose key sealed the last snapshot this phone read or wrote (0: none yet): everything still to be read is
     * sealed under that key or a newer one, so the link drops older keys ([com.stash.core.data.weblink.WebLinkRepository.dropKeysBefore]).
     */
    var snapEpoch: Int = 0,
    var logBytes: Long = 0,
    var view: SpaceView = SpaceView(),
    var configJson: String? = null,
    var configServerAt: Long = 0,
    var last: Hlc? = null,
    var joined: Map<Kind, Long> = emptyMap(),
    var baseLikes: List<BaseLike> = emptyList(),
    var basePlays: BasePlays = BasePlays(),
    var basePlaylists: Map<String, BasePl> = emptyMap(),
    /**
     * Per mirror id, the last few bases each playlist moved on from (oldest first): a remote op made concurrently with this
     * phone's base names one of them as its `parent`, and is merged three-way against it (audit A5).
     */
    var pastPlaylists: Map<String, List<BasePl>> = emptyMap(),
    var question: LikesQuestion? = null,
    var answer: LikesAnswer? = null,
    var marks: List<PendingMark> = emptyList(),
    var waiting: Boolean = false,
    /** The space is an account's (sync-v1 §11.6), as last read: a playlist deleted here is then deleted on every device. */
    var account: Boolean = false,
    var newOnesFrom: Long? = null,
    /** Mirror id → this phone's playlist. */
    var map: Map<String, MappedPl> = emptyMap(),
    /** This phone's own history clear mark (raised only by a "Clear on all your devices" from another device). */
    var clearMark: Long = 0,
    var samples: List<ClockSample> = emptyList(),
    /** Log positions (or a snapshot's `uptoSeq`) sealed under a key this phone never held: no snapshot while any is open. */
    var gaps: List<Long> = emptyList(),
    /** For diagnostics: when the last run ended (local time), how, and when a batch last went up. */
    var lastRunAt: Long = 0,
    var lastResult: String? = null,
    var lastPushAt: Long = 0,
    /** The change signal's digests at the last run (spec §9: only a real change schedules a run). */
    var digest: String? = null,
    /** Per mirror id, the songs this phone couldn't hold, carried in every version it sends (B2). */
    var ghosts: Map<String, List<Ghost>> = emptyMap(),
    /**
     * Mirror ids deleted here with "Everywhere", with the stamp of that choice: the only way a delete here goes to every device
     * (B5, S5). Kept until a batch carries it; a remote edit older than it loses, a newer one wins and drops it (sync-v1 §7.3).
     */
    var everywhere: Map<String, Hlc> = emptyMap(),
    /** Mirror ids let go here ("Only here", or deleted without a choice) that the shared settings still list: written by the next run (S2). */
    var letGo: Set<String> = emptySet(),
    /**
     * Mirror id → this phone's playlist, for a playlist deleted everywhere by another device whose copy here isn't gone yet:
     * saved, with the mapping gone, before the copy is deleted, and dropped once it is (review I1, sync-v1 §7.3). A run that
     * stopped between the two deletes it at its start; meanwhile the copy is no playlist of this phone's own (account
     * defaults, new playlists, "same songs = one"), else it would go to every device again as a new playlist.
     */
    var deleting: Map<String, Long> = emptyMap(),
    /**
     * Mirror id → this phone's read-only playlist (one a service syncs here) that the space's plain playlist of that id is a copy
     * of (#1110): a computer that took the phone's library holds the service's lists as plain playlists and sends them so. Its
     * versions are never written here (that would be a second copy beside the service's list) and nothing of it is sent; on the
     * other devices it stays as it is. Ends when the list here is gone or no longer synced, and once the settings name a
     * computer's copies ([MirrorConfig.from]).
     */
    var shadowed: Map<String, Long> = emptyMap(),
    /** Unlikes held back because one run would remove too many (N7); the listener sends or keeps them. */
    var heldRemovals: Int = 0,
    var allowRemovals: Boolean = false,
    /** Of [heldRemovals], how many take back an imported (Spotify / YouTube-only) like: the screen words that case on its own. */
    var heldExternal: Int = 0,
    /**
     * Imported likes this phone unliked in the account because "Include likes from Spotify and YouTube" went off: when it goes
     * on again exactly these are sent as likes (the "account says not liked" guard would otherwise block them for good).
     */
    var externalWithdrawn: List<WireSong> = emptyList(),
    /** Imported likes the listener chose to keep when their unlikes were held: they stay in the account while the switch is off. */
    var externalKept: List<WireSong> = emptyList(),
    /**
     * Playlist covers (sync-v1 §12): the space's records, what this phone last agreed on per playlist, the uploads and deletes
     * waiting. A record saved before covers has the defaults, which makes the next run read the log's covers from position 0.
     */
    var covers: CoverState = CoverState(),
    /**
     * The last log position whose likes' origins (sync-v1 §7.1 rule 10, `likedOn`) this phone has kept: 0 in a record saved before
     * it, which makes the next run read the log's likes again from there and fill the origins it dropped.
     */
    var likesUpto: Long = 0,
    /**
     * Songs the listener chose to keep in the space when their unlikes were held ("Keep the likes") though nothing here holds them
     * as a Stash like: liked there only on a service (their base record has no `stash`). Carried as liked with the base's origins,
     * so nothing is sent for them and no Stash like is made of them; dropped once liked here again or no longer liked there.
     */
    var keptLikes: List<WireSong> = emptyList(),
)

/**
 * What the screens and the diagnostics ask of a [MirrorRecord], read from the same file without its songs: those are passed
 * over as the file is read, so opening Library costs little however much is mirrored.
 */
@Serializable
data class MirrorSummary(
    val v: Int = 1,
    val spaceId: String,
    val seen: Long = 0,
    val snapUpto: Long = 0,
    val snapEpoch: Int = 0,
    val view: View = View(),
    val configJson: String? = null,
    val joined: Map<Kind, Long> = emptyMap(),
    val basePlaylists: Map<String, Pl> = emptyMap(),
    val question: LikesQuestion? = null,
    val waiting: Boolean = false,
    val account: Boolean = false,
    val map: Map<String, MappedPl> = emptyMap(),
    val gaps: List<Long> = emptyList(),
    val heldRemovals: Int = 0,
    val heldExternal: Int = 0,
    val lastRunAt: Long = 0,
    val lastResult: String? = null,
    val lastPushAt: Long = 0,
) {
    @Serializable data class View(val likes: List<Like> = emptyList(), val plays: List<Play> = emptyList(), val playlists: Map<String, Pl> = emptyMap())
    @Serializable data class Like(val on: Boolean)
    @Serializable data class Play(val seq: Long)
    @Serializable data class Pl(val ro: Boolean = false)

    companion object {
        fun of(r: MirrorRecord) = MirrorSummary(
            r.v, r.spaceId, r.seen, r.snapUpto, r.snapEpoch,
            View(r.view.likes.map { Like(it.on) }, r.view.plays.map { Play(it.seq) }, r.view.playlists.mapValues { Pl(it.value.ro) }),
            r.configJson, r.joined, r.basePlaylists.mapValues { Pl(it.value.ro) }, r.question, r.waiting, r.account, r.map, r.gaps,
            r.heldRemovals, r.heldExternal, r.lastRunAt, r.lastResult, r.lastPushAt,
        )
    }
}

/** The record is more than this phone's memory holds. The file stays as it is: an unreadable one starts again, this one must not. */
class MirrorTooBig : Exception("the mirror's record doesn't fit in memory")

/** Where [MirrorRecord] lives. */
interface MirrorStore {
    /** @throws MirrorTooBig when it doesn't fit in memory */
    suspend fun load(): MirrorRecord?

    /** @throws MirrorTooBig when it doesn't fit in memory; what was saved before stays */
    suspend fun save(r: MirrorRecord)

    suspend fun summary(): MirrorSummary? = load()?.let(MirrorSummary::of)

    /** Notes when and how a run that stopped ended, beside what its last save point wrote for [spaceId]; that, or null when there is none. */
    suspend fun noteEnd(spaceId: String, at: Long, how: String): MirrorSummary? {
        val kept = load()?.takeIf { it.spaceId == spaceId } ?: return null
        kept.lastRunAt = at
        kept.lastResult = how
        save(kept)
        return MirrorSummary.of(kept)
    }

    suspend fun clear()

    /**
     * The mirror id → playlist map of [spaceId], kept apart from the record, so a record that can't be read back never loses
     * which of this phone's playlists mirror which id (a rejoin would otherwise duplicate them: review N1).
     */
    suspend fun savedMap(spaceId: String): Map<String, MappedPl> = emptyMap()

    /**
     * A restore has put a backup's library in the place of the one this app started with ([LibrarySwaps]). A row number read
     * before it and one read after it are two libraries' numbers, so nothing more is sent, nor written to the library: the app
     * starts again after a restore.
     */
    fun swapped(): Boolean = false
}

/**
 * [MirrorStore] as one gzipped JSON file in `no_backup/` (written atomically). A file, not a Room row: the view of a big space
 * is several MB, past what one cursor window can read back.
 */
@OptIn(ExperimentalSerializationApi::class)
@Singleton
class FileMirrorStore internal constructor(
    private val file: File,
    private val prefs: android.content.SharedPreferences?,
    /** How many times a restore has swapped this phone's library ([LibrarySwaps.count]). */
    private val swaps: () -> Long = { 0L },
) : MirrorStore {
    @Inject constructor(@ApplicationContext context: Context) : this(
        File(context.noBackupFilesDir, FILE_NAME), context.getSharedPreferences(MAP_PREFS, Context.MODE_PRIVATE), { LibrarySwaps.count(context) },
    )

    private val lock = Mutex()
    private val atomic = AtomicFile(file)

    /**
     * The library this app started with, by [swaps]: what is written here is about that one, and nothing more is once a restore
     * swaps it ([save]). What a version that didn't say so left here is about it too.
     */
    private val library: Long by lazy {
        swaps().also { now -> if (prefs?.contains(LIBRARY_KEY) == false) prefs.edit().putLong(LIBRARY_KEY, now).commit() }
    }

    override fun swapped(): Boolean = swaps() != library

    /**
     * Whether what is kept here is about the library this app started with. After a restore with Replace it isn't: the backup's
     * library has other playlists under the same row numbers, and the next run would send those to every device in place of the
     * account's. It counts as nothing kept then, so that run is a first merge, which overwrites no playlist.
     */
    private fun aboutThisLibrary(): Boolean {
        val here = library
        return prefs == null || prefs.getLong(LIBRARY_KEY, here) == here
    }

    /**
     * Before a restore counts its swap: what is kept here says which library it is about, on the phone's disk and not only in
     * memory. What an older version left doesn't say so until it is read, and would pass for the restored library's at the next
     * start. What it says already stands. False when it can't be written: the library must not be swapped then.
     */
    internal fun saysLibrary(): Boolean {
        val here = library
        return prefs == null || prefs.edit().putLong(LIBRARY_KEY, prefs.getLong(LIBRARY_KEY, here)).commit()
    }

    override suspend fun load(): MirrorRecord? = read { WireSongSerializer.sharing { json.decodeFromStream(MirrorRecord.serializer(), it) } }
        ?.also { r -> endNote(r.spaceId)?.takeIf { it.at > r.lastRunAt }?.let { r.lastRunAt = it.at; r.lastResult = it.how } }

    override suspend fun summary(): MirrorSummary? = read { json.decodeFromStream(MirrorSummary.serializer(), it) }
        ?.let { s -> endNote(s.spaceId)?.takeIf { it.at > s.lastRunAt }?.let { s.copy(lastRunAt = it.at, lastResult = it.how) } ?: s }

    /** Beside the file, not in it: two values aren't worth reading and writing every song a second time while the run still holds them. */
    override suspend fun noteEnd(spaceId: String, at: Long, how: String): MirrorSummary? {
        if (prefs == null) return super.noteEnd(spaceId, at, how)
        val kept = summary()?.takeIf { it.spaceId == spaceId } ?: return null
        prefs.edit().putString(END_KEY, json.encodeToString(EndNote.serializer(), EndNote(spaceId, at, how))).apply()
        return kept.copy(lastRunAt = at, lastResult = how)
    }

    private fun endNote(spaceId: String): EndNote? =
        prefs?.getString(END_KEY, null)?.let { runCatching { json.decodeFromString(EndNote.serializer(), it) }.getOrNull() }?.takeIf { it.spaceId == spaceId }

    /** The file through [decode] as it is unpacked: a big record is far more text than one piece of memory can hold. */
    private suspend fun <T> read(decode: (InputStream) -> T): T? = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!file.exists() || !aboutThisLibrary()) return@withLock null
            try {
                GZIPInputStream(atomic.openRead(), BUFFER).buffered(BUFFER).use(decode)
            } catch (e: OutOfMemoryError) {
                throw MirrorTooBig()
            } catch (e: Exception) {
                null // unreadable: start again (a fresh record joins every kind again, which is safe)
            }
        }
    }

    override suspend fun save(r: MirrorRecord): Unit = withContext(Dispatchers.IO) {
        lock.withLock {
            // From a run still going after a restore: it is about the library before it, and of no use to the next start.
            if (swapped()) return@withLock
            file.parentFile?.mkdirs()
            val out = atomic.startWrite()
            try {
                val gz = GZIPOutputStream(out, BUFFER)
                json.encodeToStream(MirrorRecord.serializer(), r, gz)
                gz.finish()
                atomic.finishWrite(out)
                prefs?.edit()?.putString(MAP_KEY, json.encodeToString(MapBackup.serializer(), MapBackup(r.spaceId, r.map)))?.putLong(LIBRARY_KEY, library)?.apply()
                Unit
            } catch (e: OutOfMemoryError) {
                atomic.failWrite(out)
                throw MirrorTooBig()
            } catch (e: Exception) {
                atomic.failWrite(out)
                throw e
            }
        }
    }

    override suspend fun clear(): Unit = withContext(Dispatchers.IO) {
        lock.withLock {
            atomic.delete()
            prefs?.edit()?.remove(MAP_KEY)?.remove(END_KEY)?.commit()
        }
        Unit
    }

    override suspend fun savedMap(spaceId: String): Map<String, MappedPl> = withContext(Dispatchers.IO) {
        val text = prefs?.getString(MAP_KEY, null)?.takeIf { aboutThisLibrary() } ?: return@withContext emptyMap()
        runCatching { json.decodeFromString(MapBackup.serializer(), text) }.getOrNull()?.takeIf { it.spaceId == spaceId }?.map.orEmpty()
    }

    @Serializable
    internal data class MapBackup(val spaceId: String, val map: Map<String, MappedPl>)

    @Serializable
    internal data class EndNote(val spaceId: String, val at: Long, val how: String)

    companion object {
        const val FILE_NAME = "stash_mirror.json.gz"

        /** Excluded from backups and transfers with the rest of the link's state. */
        const val MAP_PREFS = "weblink_mirror"
        private const val MAP_KEY = "map"
        private const val END_KEY = "end"
        private const val LIBRARY_KEY = "library"
        private const val BUFFER = 32 * 1024
        internal val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
            explicitNulls = false
        }
    }
}
