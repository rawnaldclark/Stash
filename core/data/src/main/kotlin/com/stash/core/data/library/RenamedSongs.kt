package com.stash.core.data.library

import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The songs the listener renamed (Edit details), found by the names they have now: for what knows a song only by its names, and
 * asks Last.fm or YouTube about it. A radio's seed, a mix's "sounds like" song and a day's most played songs are such. Who has
 * the row asks [SongEdits.asItCame] or [SongEdits.lookUpAs] instead.
 */
@Singleton
class RenamedSongs @Inject constructor(private val edits: SongEdits, private val trackDao: TrackDao) {

    /** [row] as the listener named it, and [cameAs], the same row with the names it came with. */
    class Renamed(val row: TrackEntity, val cameAs: TrackEntity) {
        /** Whether this is the song now called [title] by [artist]. Another video is another song that has the same names. */
        fun isCalled(title: String, artist: String, videoId: String? = null): Boolean =
            same(row.title, title) && same(row.artist, artist) && sameVideo(videoId)

        /** Whether this is the song that came as [title] by [artist]. */
        fun wasCalled(title: String, artist: String, videoId: String? = null): Boolean =
            same(cameAs.title, title) && same(cameAs.artist, artist) || (!videoId.isNullOrBlank() && videoId == row.youtubeId)

        private fun sameVideo(videoId: String?) =
            videoId.isNullOrBlank() || row.youtubeId.isNullOrBlank() || videoId == row.youtubeId
    }

    /** Every song with another title or artist than it came with. Few have any, and then this reads no song at all. */
    suspend fun all(): List<Renamed> {
        val edited = edits.all.first()
        if (edited.isEmpty()) return emptyList()
        return trackDao.getByIds(edited.keys.toList()).mapNotNull { row ->
            val came = edited[row.id]?.firstNamesOn(row) ?: return@mapNotNull null
            if (came.title == row.title && came.artist == row.artist) null else Renamed(row, came)
        }
    }

    private companion object {
        private val SPACES = Regex("\\s+")

        fun same(a: String, b: String) = a.trim().replace(SPACES, " ").equals(b.trim().replace(SPACES, " "), ignoreCase = true)
    }
}
