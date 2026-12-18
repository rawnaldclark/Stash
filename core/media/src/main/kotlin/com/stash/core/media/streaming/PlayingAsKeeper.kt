package com.stash.core.media.streaming

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Metadata
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import com.stash.core.model.CatalogDetails
import com.stash.core.model.CatalogDisplay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Keeps the playing song's item showing what its audio is ([PlayingAs]): inside the playback
 * service, on the player itself, so the notification, the lock screen, the widget, a car, a
 * Bluetooth display, the queue and Now Playing all read one answer, and so it works with no app
 * screen ever opened (playback started from a car).
 *
 * **What the audio is**, for the song the player is on:
 *  - an item that is a stream's URL says so itself (the stream stamps on it, [PlayingAs.heardOn]);
 *  - a `stash-resolve://` placeholder plays what its data source opened ([onSlotOpened], told by
 *    the source for that very slot: the truth, also after a busy fallback is resolved again). Until
 *    it has opened, a guess from what is already known for free ([guess]: the link the look-ahead
 *    resolved, else the match Tidal's cache holds), so a song matched before does not show its
 *    YouTube title and video frame first;
 *  - a downloaded file says what it is in its own tags ([FileCatalogTags]).
 *
 * **How it is shown.** [Player.replaceMediaItem] with the same URI and other metadata: Media3 hands
 * that to the source the slot already has (`canUpdateMediaItem`), so nothing is prepared again:
 * no gap, no restart, no position jump. Two slots are kept: the song playing, and the one after it
 * once what it plays is known (its source opens while this song still plays), so the next song
 * starts already showing what it is rather than its row for a moment.
 *
 * **No loop.** [keep] is a comparison, not a command: it writes only when an item does not show
 * what it should, and the write itself makes the next comparison equal. The player's own
 * timeline event for the write lands back here and finds nothing to do. Should another writer keep
 * undoing it (a controller putting the row's item back again and again), the same write for the
 * same slot is made at most [MAX_SAME_WRITES] times in a row ([mayWrite]).
 *
 * Main thread, except [onSlotOpened].
 */
@OptIn(UnstableApi::class)
internal class PlayingAsKeeper(
    private val scope: CoroutineScope,
    /** The player whose current item is kept; null while there is none to keep (casting, a Listen Together session). */
    private val master: () -> Player?,
    /**
     * What a placeholder's song will most likely play, from what is already on the phone: no
     * request, no allowance spent. Null when nothing is known (the row is then left showing).
     */
    private val guess: suspend (trackId: Long) -> Heard?,
) {
    private sealed interface Opened {
        data class Stream(val heard: Heard) : Opened
        data object File : Opened
    }

    /** What each placeholder's data source opened, by the slot's own URI (a slot put back has a new one). */
    private val opened = lru<Opened>()

    /** [guess]'s answers by slot URI. */
    private val guesses = lru<Heard>()

    /** What each played file's tags said, by URI: known at once the next time the file plays. */
    private val files = lru<Heard>()

    private val guessing = HashSet<String>()

    /** The last write made for each slot (what it was to show) and how often in a row: the loop valve ([mayWrite]). */
    private val writes = lru<Pair<String, Int>>()

    /**
     * A placeholder's data source opened [stream] for the slot [slot], or the row's downloaded file
     * ([stream] null). Any thread (the loader's).
     */
    fun onSlotOpened(slot: Uri, stream: StreamUrl?) {
        val key = slot.toString()
        synchronized(opened) { opened[key] = if (stream == null) Opened.File else Opened.Stream(Heard.of(stream)) }
        scope.launch { master()?.let(::keep) }
    }

    /** [player]'s events: a new song, a changed queue or newly read tracks are when what is shown may be wrong. */
    fun onEvents(player: Player, events: Player.Events) {
        if (!events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED, Player.EVENT_TRACKS_CHANGED)) return
        if (master() !== player) return
        if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) lookAhead(player)
        keep(player)
    }

    /** [player] became the one that is heard (a crossfade's swap, the end of a cast): its song is looked at now. */
    fun onMaster(player: Player) {
        if (master() !== player) return
        lookAhead(player)
        keep(player)
    }

    /**
     * Makes [player]'s current item show what its audio is, if it does not, and the next one too
     * once that is known.
     */
    fun keep(player: Player) {
        val count = player.mediaItemCount
        if (count == 0) return
        val current = player.currentMediaItemIndex
        if (current !in 0 until count) return
        keepSlot(player, current, playing = true)
        val next = player.nextMediaItemIndex
        if (next != C.INDEX_UNSET && next != current && next < player.mediaItemCount) keepSlot(player, next, playing = false)
    }

    private fun keepSlot(player: Player, index: Int, playing: Boolean) {
        val item = player.getMediaItemAt(index)
        val heard = heardFor(item, player.takeIf { playing }) ?: return
        val shown = PlayingAs.showing(item, heard) ?: return
        if (!mayWrite("${item.mediaId}|${item.localConfiguration?.uri}", PlayingAs.shownFor(item, heard).toString())) return
        player.replaceMediaItem(index, shown)
    }

    /**
     * Whether [slot] may be written to show [shown]: not once that very write has been made
     * [MAX_SAME_WRITES] times in a row for the slot. Having to make it again means something else
     * undid it, and a loop of replaces (each an update to every controller and the notification)
     * is worse than a title left as the row's. A write of something else (the audio changed) starts
     * the count again, and a slot put back has a new URI, and so its own count.
     */
    private fun mayWrite(slot: String, shown: String): Boolean {
        val last = writes[slot]
        val made = if (last?.first == shown) last.second else 0
        if (made >= MAX_SAME_WRITES) {
            if (made == MAX_SAME_WRITES) {
                writes[slot] = shown to made + 1
                Log.w(TAG, "shown details undone $MAX_SAME_WRITES times for one slot; leaving it")
            }
            return false
        }
        writes[slot] = shown to made + 1
        return true
    }

    /**
     * What [item] plays; null when that is not known (yet), and the item is left as it is.
     * [player]: the player whose tracks are this item's (it is the one playing), or null for an
     * item that is not playing yet, whose file was not read.
     */
    private fun heardFor(item: androidx.media3.common.MediaItem, player: Player?): Heard? {
        val uri = item.localConfiguration?.uri ?: return null
        val key = uri.toString()
        return when (uri.scheme?.lowercase()) {
            STASH_RESOLVE_SCHEME -> {
                // A Listen Together item plays the host's recording, not this row's match.
                if (isRowOverride(uri)) return null
                when (val o = synchronized(opened) { opened[key] }) {
                    is Opened.Stream -> o.heard
                    Opened.File -> fromFile(key, player)
                    null -> synchronized(guesses) { guesses[key] }
                }
            }
            "file", "content" -> fromFile(key, player)
            "http", "https" -> PlayingAs.heardOn(item)
            else -> null
        }
    }

    /** What the file the player is on says it is: from its tracks once read, else from the last time it played. */
    private fun fromFile(key: String, player: Player?): Heard? {
        val read = player?.let { FileCatalogTags.read(it.currentTracks) }
        if (read != null) synchronized(files) { files[key] = read }
        return read ?: synchronized(files) { files[key] }
    }

    /**
     * Asks [guess] for the song [player] is on and the one after it, when they are placeholders
     * nothing has opened yet: the answer for the next song is then in hand the moment it starts.
     */
    private fun lookAhead(player: Player) {
        player.currentMediaItem?.let(::guessFor)
        val next = player.nextMediaItemIndex
        if (next != C.INDEX_UNSET && next < player.mediaItemCount) guessFor(player.getMediaItemAt(next))
    }

    private fun guessFor(item: androidx.media3.common.MediaItem) {
        val uri = item.localConfiguration?.uri ?: return
        if (uri.scheme != STASH_RESOLVE_SCHEME || isRowOverride(uri)) return
        val trackId = uri.lastPathSegment?.toLongOrNull() ?: return
        val key = uri.toString()
        if (synchronized(opened) { opened[key] } != null) return
        if (!guessing.add(key)) return
        scope.launch {
            val heard = try {
                guess(trackId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "guess failed: ${e.javaClass.simpleName}")
                null
            } finally {
                guessing.remove(key)
            }
            synchronized(guesses) { if (heard != null) guesses[key] = heard else guesses.remove(key) }
            if (heard != null) master()?.let(::keep)
        }
    }

    private fun <V> lru(): LinkedHashMap<String, V> = object : LinkedHashMap<String, V>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?): Boolean = size > KEPT
    }

    private companion object {
        const val TAG = "PlayingAs"

        /** Slots remembered: the song playing, its neighbours, and a few a listener skips back to. */
        const val KEPT = 64

        /** How often in a row the very same write is made for one slot before it is left alone ([mayWrite]). */
        const val MAX_SAME_WRITES = 3
    }
}

/**
 * What a downloaded file's own tags say it is.
 *
 * A file Stash downloaded from a trusted catalog is tagged with that catalog's title, artist and
 * album, and marked as such ([CatalogDisplay.FILE_TAG], a Vorbis comment naming the source). Only a
 * marked file's tags are shown: every other file's tags are its row's words as they were when it
 * was tagged (or whatever a file the user brought in carries), and the row is shown for those.
 *
 * Read from what the player's extractor found ([Tracks]): no file is opened here. FLAC only: the
 * marker is a Vorbis comment, which the M4A a Tidal AAC download makes cannot carry.
 */
@OptIn(UnstableApi::class)
internal object FileCatalogTags {

    /**
     * What the selected audio track's tags say: the catalog's details for a marked file,
     * [Heard.ROW] for any other, null while no audio track is known (nothing read yet).
     */
    fun read(tracks: Tracks): Heard? {
        val format = tracks.groups
            .firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
            ?.let { group -> (0 until group.length).firstOrNull { group.isTrackSelected(it) }?.let { group.getTrackFormat(it) } }
            ?: return null
        return from(format.metadata)
    }

    /** [read] for one track's [metadata]. */
    fun from(metadata: Metadata?): Heard {
        metadata ?: return Heard.ROW
        var marker: String? = null
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        for (i in 0 until metadata.length()) {
            val comment = metadata[i] as? VorbisComment ?: continue
            // Vorbis comment names are case-insensitive, and the first of a repeated one is the tagger's main value.
            when (comment.key.uppercase()) {
                CatalogDisplay.FILE_TAG -> marker = marker ?: comment.value
                "TITLE" -> title = title ?: comment.value
                "ARTIST" -> artist = artist ?: comment.value
                "ALBUM" -> album = album ?: comment.value
            }
        }
        if (marker.isNullOrBlank()) return Heard.ROW
        val details = CatalogDetails.of(title, artist, album) ?: return Heard.ROW
        return Heard(CatalogDisplay.ORIGIN_FILE, details, cover = null)
    }
}
