package com.stash.core.data.weblink.mirror

import com.stash.core.data.weblink.handoff.WireSong
import com.stash.core.data.weblink.merge.Follow
import com.stash.core.data.weblink.merge.LikedSong
import com.stash.core.data.weblink.merge.PlayRec

/**
 * One of this phone's playlists as the mirror sees it. [ro]: synced from Spotify or YouTube Music (it mirrors phone → web only).
 * [copyOf]: the mirror id this playlist was made here for, as a new playlist holding another device's (null: one of this phone's
 * own, also one that became one of the space's by "same songs = one"). [was]: the mirror id it was made here for before a backup was
 * restored, until it is known to be that one again ([MirrorLibrary.release], [MirrorLibrary.takeKeyBack]). [keepOffline]: its page's
 * Download switch is on.
 */
data class LocalPlaylist(
    val id: Long,
    val name: String,
    val createdAt: Long,
    val ro: Boolean,
    val follow: Follow?,
    val songs: Int,
    val copyOf: String? = null,
    val keepOffline: Boolean = false,
    val was: String? = null,
)

/**
 * A playlist's cover here, as the mirror sees it (sync-v1 §12.1): [None] (no cover), a JPEG the mirror carries ([Jpeg]: the hash of
 * its bytes and its size in pixels), or one it doesn't ([Other]: not a JPEG of this phone's own making, too big, a picture from
 * a service). A cover the mirror doesn't carry never goes, and never counts as a change.
 */
sealed interface LocalCover {
    data object None : LocalCover

    data object Other : LocalCover

    data class Jpeg(val sha: String, val w: Int, val h: Int, val size: Int) : LocalCover
}

/** A mirrored playlist written here: its id, and per song of the list whether this phone holds it. */
data class PutPlaylist(val id: Long, val held: List<Boolean>)

/**
 * What a like write did here, by row: the songs newly liked (a song already a Stash like isn't), and the Stash likes cleared.
 * The mirror sends a browser's live changes on from this ([MirrorLibrary.sendOn]).
 */
data class LikeWrite(val liked: List<Pair<WireSong, Long>> = emptyList(), val unliked: List<Pair<WireSong, Long>> = emptyList())

/**
 * A local playlist's content now: [items] are the songs the mirror carries.
 *
 * @property held rows here the mirror doesn't carry (not in [items]): songs it can't describe (a file with no tags, which no
 *   other device could ever find) and songs past the [MirrorWire.MAX_PL_ITEMS] it carries. They stay here when another
 *   device's version is written ([MirrorLibrary.putPlaylist]; review M4). "The same songs" as one in the space (sync-v1 §7.4)
 *   goes by [items] alone; a playlist that holds nothing but such rows is only ever one with no songs there either.
 * @property overCap some held rows are songs past [MirrorWire.MAX_PL_ITEMS]: a song an insert pushes past it would read as
 *   removed, so such a playlist is not sent while it is that long.
 * @property order every row's id, carried or held, in the order the screen shows them: what [MirrorLibrary.putPlaylist] is
 *   told was read, so a move made after the read is never reset (review M-g).
 */
data class LocalVersion(
    val name: String,
    val items: List<WireSong>,
    val follow: Follow?,
    val ro: Boolean,
    val held: Int = 0,
    val overCap: Boolean = false,
    val order: List<Long> = emptyList(),
)

/**
 * The phone's library as the mirror reads and writes it (spec §7; sync-v1 §7). A mirrored like is a Stash like, an unlike only
 * clears a Stash like, and a play from another device goes into History marked with its origin (never scrobbled to Last.fm
 * from here, never fed to mixes). Only a browser's live changes go further, on this phone's own switches ([PhoneOnward]).
 */
interface MirrorLibrary {
    /**
     * Liked songs, newest like first, each with where it is liked ([LikedSong.likedOn], sync-v1 §7.1 rule 7: `stash` for a Stash
     * like, and each service whose Liked Songs list holds it); [LikedSong.external]: liked only through a service's list.
     */
    suspend fun likes(): List<LikedSong<WireSong>>

    /**
     * The services whose Liked Songs list this phone syncs (`spotify`, `youtube`, `soundcloud`): with `stash`, the origins it
     * decides (`owns`), a service only for the likes its list here has held ([BaseLike.listed]).
     */
    suspend fun likeServices(): Set<String>

    /**
     * Likes [on] as Stash likes (at [at]); clears the Stash likes of [off] (only a Stash like can be cleared: a service's list is
     * never touched). Says what it changed.
     */
    suspend fun setLikes(on: List<WireSong>, off: List<WireSong>, at: Long): LikeWrite

    /**
     * Sends a browser's live like changes (track id → liked), already applied here, on to Spotify, YouTube Music and Last.fm on
     * this phone's switches ([PhoneOnward]). The mirror calls it once a run, with what it chose to send.
     */
    suspend fun sendOn(likes: List<Pair<Long, Boolean>>) {}

    /** This phone's own plays (no origin) that started at or after [since], newest first, at most [limit]. */
    suspend fun ownPlays(since: Long, limit: Int = 50_000): List<PlayRec<WireSong>>

    /** When the [n]-th newest own play started (1-based), or 0 when there are fewer. */
    suspend fun ownPlayAt(n: Int): Long

    /**
     * Adds plays from another device ([PlayRec.origin] set); a play already here (same words and start) is skipped. [live]: a
     * browser's plays just read from the log, which go on to YouTube Music history when that switch is on here and they are
     * under an hour old. False for a first merge or a snapshot.
     */
    suspend fun addPlays(plays: List<PlayRec<WireSong>>, live: Boolean = false)

    /** Drops the plays that came from [origin] and started before [before]. */
    suspend fun dropPlaysFrom(origin: String, before: Long)

    /** Drops every other device's plays that started before [before]; never this phone's own (sync-v1 §7.2). */
    suspend fun dropOthersBefore(before: Long)

    /**
     * "Clear on all your devices" from another device: drops the plays before [before] that the mirror covers (every play from
     * another device, and this phone's own from [floor] on).
     */
    suspend fun dropPlaysBefore(before: Long, floor: Long)

    /** The playlists one can choose to mirror. */
    suspend fun playlists(): List<LocalPlaylist>

    /**
     * Which of [ids] (as Send to computer's file names a list, [MirrorConfig.from]) are lists of this phone's that the mirror
     * never sends from here (a playlist or mix a service syncs, a saved album, a Stash Mix), each with whether it is shown here
     * now ([shownNow]) with songs on it. One that isn't (a list left off in Download mode, a mix its service stopped offering, a
     * list the listener removed, Stash Mixes switched off) counts too: a computer's copy of it isn't wanted back as a playlist.
     */
    suspend fun listsHere(ids: Set<String>): Map<String, Boolean> = emptyMap()

    /**
     * The lists the listener sees now, by id: the playlists and saved albums in Library and the mixes on Home. An active row
     * isn't enough: in Download mode a list that is switched off, with nothing of it on the phone, is in the Sync tab alone.
     */
    suspend fun shownNow(): Set<Long> = emptySet()

    /** [localId]'s content now, or null when it is gone. */
    suspend fun playlist(localId: Long): LocalVersion?

    /**
     * Writes a mirrored playlist: replaces [localId]'s name and the songs the mirror carries, or makes it (CUSTOM,
     * `custom_sync_<mirrorId>`) when [localId] is null or gone. The rows the mirror doesn't carry ([LocalVersion.held]) stay,
     * each right after the song it followed. Says which of [items] it holds (a song with no row here, or a repeat the
     * library keeps once, isn't). Throws, writing nothing, when the songs couldn't be matched at all. [shown]: the rows as the
     * run read them ([LocalVersion.order]); when the playlist changed here since, the listener's own order is kept (review M-g).
     */
    suspend fun putPlaylist(localId: Long?, mirrorId: String, name: String, items: List<WireSong>, shown: List<Long>? = null): PutPlaylist

    suspend fun deletePlaylist(localId: Long)

    /**
     * [localId]'s cover now (sync-v1 §12), or null when the playlist is gone. A library that doesn't say what its covers are
     * answers [LocalCover.Other] (never "none": that, with a base, would read as a removal and be sent over everyone's cover).
     */
    suspend fun cover(localId: Long): LocalCover? = LocalCover.Other

    /** The bytes of [localId]'s cover when it is a [LocalCover.Jpeg], else null. */
    suspend fun coverBytes(localId: Long): ByteArray? = null

    /**
     * Writes [jpeg] as [localId]'s cover, or removes the cover ([jpeg] null) when it is one of this phone's own making: what the
     * space says, not an edit made here. Nothing but the cover changes: not the songs, the name or the playlist's place.
     * Only while the playlist's cover is still [expect], what the run decided on (a picture picked meanwhile is not overwritten):
     * false, and nothing written, when it changed or the cover can't be written.
     */
    suspend fun setCover(localId: Long, jpeg: ByteArray?, expect: LocalCover): Boolean = false

    /**
     * Unlinked: forget what only the mirror needed (the identities loosely matched rows stand for, and which playlists it made
     * here: they are this phone's own from now on).
     */
    suspend fun forget() {}

    /**
     * A first merge begins: the playlists the mirror made here are this phone's own again, so it decides about each. Which mirror id
     * each was made for stays known ([LocalPlaylist.was]). What loosely matched rows stand for stays too, where the row still is
     * that song: without it, a playlist with a song this phone holds under other words would no longer be the same songs as the
     * account's, and come in a second time after every restored backup.
     */
    suspend fun release() {}

    /**
     * Playlist [localId] is the space's [mirrorId] again, the one it was made here for ([LocalPlaylist.was]): it goes by its lasting
     * id again. Send to computer names it by that id, a backup merged later finds it by it, and "Add to YouTube Music" remembers it
     * by it: under another, each takes it for one more playlist.
     */
    suspend fun takeKeyBack(localId: Long, mirrorId: String) {}
}

/** A restore has put another library here than the one the run was reading ([MirrorStore.swapped]). */
internal class LibrarySwapped : Exception("The library was restored from a backup during the run.")

/**
 * [lib] with [check] before every write, which throws ([LibrarySwapped]) once a restore has put another library here. Until the
 * app starts again after one, a run still going holds the row numbers of the library before it: its next cover would go on another
 * playlist, and its next delete would take one of the restored ones. A write added to [MirrorLibrary] belongs here too.
 */
internal class CheckedLibrary(private val lib: MirrorLibrary, private val check: () -> Unit) : MirrorLibrary by lib {
    override suspend fun setLikes(on: List<WireSong>, off: List<WireSong>, at: Long): LikeWrite {
        check()
        return lib.setLikes(on, off, at)
    }

    override suspend fun sendOn(likes: List<Pair<Long, Boolean>>) {
        check()
        lib.sendOn(likes)
    }

    override suspend fun addPlays(plays: List<PlayRec<WireSong>>, live: Boolean) {
        check()
        lib.addPlays(plays, live)
    }

    override suspend fun dropPlaysFrom(origin: String, before: Long) {
        check()
        lib.dropPlaysFrom(origin, before)
    }

    override suspend fun dropOthersBefore(before: Long) {
        check()
        lib.dropOthersBefore(before)
    }

    override suspend fun dropPlaysBefore(before: Long, floor: Long) {
        check()
        lib.dropPlaysBefore(before, floor)
    }

    override suspend fun putPlaylist(localId: Long?, mirrorId: String, name: String, items: List<WireSong>, shown: List<Long>?): PutPlaylist {
        check()
        return lib.putPlaylist(localId, mirrorId, name, items, shown)
    }

    override suspend fun deletePlaylist(localId: Long) {
        check()
        lib.deletePlaylist(localId)
    }

    override suspend fun setCover(localId: Long, jpeg: ByteArray?, expect: LocalCover): Boolean {
        check()
        return lib.setCover(localId, jpeg, expect)
    }

    override suspend fun forget() {
        check()
        lib.forget()
    }

    override suspend fun release() {
        check()
        lib.release()
    }

    override suspend fun takeKeyBack(localId: Long, mirrorId: String) {
        check()
        lib.takeKeyBack(localId, mirrorId)
    }
}
