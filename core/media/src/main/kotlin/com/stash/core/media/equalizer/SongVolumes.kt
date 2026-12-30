package com.stash.core.media.equalizer

import android.util.Log
import com.stash.core.data.library.SongVolumeStore
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.tuning.SongOnStream
import com.stash.core.media.tuning.SongStreams
import com.stash.core.model.Track
import com.stash.core.model.isScannedSong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The volumes the listener gave single songs, in whole dB, by the number a player holds for a song. */
class GivenVolumes(private val byId: Map<Long, Int> = emptyMap()) {
    /** Some song is turned up ([SongVolume.anyRaised]). */
    val anyRaised: Boolean = byId.values.any { it > 0 }

    /** What song [songId] was given, in dB; 0 for none. */
    fun of(songId: Long?): Float = songId?.let { byId[it] }?.toFloat() ?: 0f
}

/**
 * A volume of its own for any song ("This song" in the Sound sheet). The one writer: [set] is heard at once and kept in
 * [SongVolumeStore] right after. Each player's output asks for the song its frames belong to ([onStream]), as a crossfade
 * plays two songs, each at its own.
 *
 * Main thread, but for [given] and what [onStream] returns.
 */
@Singleton
class SongVolumes @Inject constructor(
    private val store: SongVolumeStore,
    private val musicRepository: MusicRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _given = MutableStateFlow(GivenVolumes())
    val given: StateFlow<GivenVolumes> = _given.asStateFlow()

    private val nowPlaying = MutableStateFlow<Long?>(null)

    /** The volume of the song that is playing, in dB: what the signal path says. */
    val playing: StateFlow<Float> = combine(given, nowPlaying) { volumes, id -> volumes.of(id) }.stateIn(scope, SharingStarted.Eagerly, 0f)

    private var stored: Map<Long, Int> = emptyMap()

    /** What the listener set that [stored] doesn't say yet; for the rest of this run where it can't be kept. */
    private val fresh = HashMap<Long, Int>()

    private val toKeep = LinkedHashMap<Long, Pair<Track, Int>>()
    private val keepNow = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            orLog("forget") { store.forgetGone() }
            store.all.catch { Log.w(TAG, "can't read the song volumes", it) }.collect { kept ->
                stored = kept
                fresh.entries.removeAll { (id, db) -> (kept[id] ?: 0) == db }
                publish()
            }
        }
        scope.launch {
            for (go in keepNow) {
                while (toKeep.isNotEmpty()) {
                    val (track, db) = toKeep.remove(toKeep.keys.first()) ?: break
                    // A stream that was never saved gets its row, as a like would give it one; an All Songs file has its own number.
                    orLog("keep") { store.set(if (track.isScannedSong) track.id else musicRepository.ensureTrackPersisted(track), db) }
                }
            }
        }
    }

    /** [track] plays [db] louder (below 0: quieter) from now on, whole dB within [SongVolume.MAX_DB]; 0: as it is. */
    fun set(track: Track, db: Float) {
        val want = SongVolume.within(db)
        if (track.id == 0L || given.value.of(track.id) == want.toFloat()) return
        fresh[track.id] = want
        toKeep[track.id] = track to want
        publish()
        keepNow.trySend(Unit)
    }

    /** The playback service: song [songId] is the one that is heard now, null when none is. */
    fun nowPlays(songId: Long?) {
        nowPlaying.value = songId
    }

    /** What one player's output asks about the songs on [streams]. [untouched]: it goes to a DAC kept bit-perfect, where no song is changed. */
    fun onStream(streams: SongStreams, untouched: () -> Boolean): SongVolume = object : SongVolume {
        // Looked up when the song or the volumes change, not on every buffer.
        private var song: SongOnStream? = null
        private var volumes: GivenVolumes? = null
        private var db = 0f

        override fun serial(): Int = streams.current.serial

        override fun db(): Float {
            if (untouched()) return 0f
            val nowOn = streams.current
            val now = given.value
            if (nowOn !== song || now !== volumes) {
                song = nowOn
                volumes = now
                db = now.of(nowOn.songId)
            }
            return db
        }

        override fun anyRaised(): Boolean = given.value.anyRaised && !untouched()
    }

    private fun publish() {
        val all = HashMap(stored)
        for ((id, db) in fresh) if (db == 0) all.remove(id) else all[id] = db
        _given.value = GivenVolumes(all)
    }

    private inline fun orLog(what: String, body: () -> Unit) {
        try {
            body()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "song volumes: couldn't $what", e)
        }
    }

    private companion object {
        const val TAG = "SongVolumes"
    }
}
