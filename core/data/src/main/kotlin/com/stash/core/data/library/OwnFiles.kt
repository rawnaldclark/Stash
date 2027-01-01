package com.stash.core.data.library

import com.stash.core.common.TrackCanonical
import com.stash.core.data.db.dao.OwnFile
import com.stash.core.data.db.dao.ScannedSongDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.mapper.toDomain
import com.stash.core.data.prefs.OwnFilesPreference
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import com.stash.core.model.isScannedSong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/**
 * "Play my own files first": which of the listener's own files plays in place of a song Stash would stream or download.
 *
 * The files are the ones they already gave Stash: the folders of On this device, and files they imported. A file stands
 * in for a song by [TrackCanonical]'s rule, as a cloud copy does: the same title and artist, the same version (a live
 * take is another recording), and a length within [DURATION_TOLERANCE_MS] when both are known.
 *
 * Only a link, made when a song plays or a sync asks: nothing is written to the song's row. The file stays the
 * listener's, so nothing that deletes, moves, retags or replaces a download can reach it.
 */
@Singleton
class OwnFiles internal constructor(
    private val preference: OwnFilesPreference,
    private val dao: ScannedSongDao,
    scope: CoroutineScope,
) {
    @Inject constructor(preference: OwnFilesPreference, dao: ScannedSongDao) :
        this(preference, dao, CoroutineScope(SupervisorJob() + Dispatchers.Default))

    /** Files that wouldn't open: not offered again until the app restarts. */
    private val failed = MutableStateFlow<Set<String>>(emptySet())

    /** The files that can stand in now; empty while the switch is off. Lists that show or count them collect this. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val index: StateFlow<OwnFileIndex> = preference.playFirst
        .flatMapLatest { on -> if (on) dao.observeOwnFiles().distinctUntilChanged().map { OwnFileIndex(it) } else flowOf(OwnFileIndex.NONE) }
        .combine(failed) { index, gone -> if (gone.isEmpty()) index else index.without(gone) }
        .stateIn(scope, SharingStarted.Eagerly, OwnFileIndex.NONE)

    /** The file that plays in place of [track], or null. From what is loaded, so a queue can ask it for its songs. */
    fun standInFor(track: Track): OwnFile? = index.value.standInFor(track)?.takeUnless { it.uri in failed.value }

    /** [index] read now, for a sync that can start before anything is loaded. */
    suspend fun current(): OwnFileIndex =
        if (preference.playFirst.first()) OwnFileIndex(dao.getOwnFiles()).without(failed.value) else OwnFileIndex.NONE

    /** [uri] is gone or won't play: the song streams instead. */
    fun markFailed(uri: String) = failed.update { it + uri }

    companion object {
        /** What Now Playing's item says a song plays from ([com.stash.core.model.Track.streamOrigin]) when it is one of these. */
        const val ORIGIN = "own"

        /** Lengths this close are the same recording (tags and catalogs round differently). */
        const val DURATION_TOLERANCE_MS = 3_000L
    }
}

/** The listener's own files by title and artist. */
class OwnFileIndex(files: List<OwnFile>) {
    private val byWords: Map<String, List<OwnFile>> = files
        .filter { it.fileSizeBytes == 0L || it.fileSizeBytes >= com.stash.core.common.constants.StashConstants.MIN_PLAYABLE_LOCAL_BYTES }
        .groupBy { words(it.title, it.artist).orEmpty() }
        .filterKeys { it.isNotEmpty() }

    val isEmpty: Boolean get() = byWords.isEmpty()

    fun standInFor(track: Track): OwnFile? {
        if (byWords.isEmpty() || !canBeStoodInFor(track)) return null
        // A song the listener renamed (Edit details) is still the one it came as; their file can carry either name.
        val first = FirstNames.of(track.id)
        return first?.let { fileOf(it.title, it.artist, track.durationMs) } ?: fileOf(track.title, track.artist, track.durationMs)
    }

    private fun fileOf(title: String, artist: String, durationMs: Long): OwnFile? {
        val candidates = byWords[words(title, artist) ?: return null] ?: return null
        return candidates
            .filter { TrackCanonical.sameVersion(title, it.title) }
            .filter { durationMs <= 0 || it.durationMs <= 0 || abs(durationMs - it.durationMs) <= OwnFiles.DURATION_TOLERANCE_MS }
            // The same song twice: the lossless one, else the bigger file.
            .maxWithOrNull(compareBy({ it.fileFormat.lowercase() in LOSSLESS }, { it.fileSizeBytes }))
    }

    fun standInFor(track: TrackEntity): OwnFile? = if (byWords.isEmpty()) null else standInFor(track.toDomain())

    internal fun without(uris: Set<String>): OwnFileIndex =
        if (uris.isEmpty()) this else OwnFileIndex(byWords.values.flatten().filterNot { it.uri in uris })

    companion object {
        val NONE = OwnFileIndex(emptyList())

        private val LOSSLESS = setOf("flac", "alac", "wav", "aiff", "aif")

        private fun words(title: String, artist: String): String? {
            val t = TrackCanonical.title(title)
            val a = TrackCanonical.artist(artist)
            return if (TrackCanonical.isBlankKey(t, a)) null else "$t\u0000$a"
        }

        /**
         * A song whose audio Stash still has to find: not one that is downloaded, not a file of the listener's itself, not
         * one of their cloud songs, and not one whose audio they picked by hand or that is one exact upload (SoundCloud).
         */
        private fun canBeStoodInFor(track: Track): Boolean =
            !track.isDownloaded && !track.isScannedSong && track.matchPickedAt == null &&
                track.soundCloudId == null && track.source != MusicSource.CLOUD && track.source != MusicSource.DEVICE && track.source != MusicSource.SOUNDCLOUD
    }
}
