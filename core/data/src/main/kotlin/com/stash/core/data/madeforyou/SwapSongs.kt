package com.stash.core.data.madeforyou

import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.dao.TrackTagDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.mix.LeftOut
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * Another of the listener's own songs for the place of one they swap out: one tagged like it, else like the playlist, else one they
 * play a lot. All of it is on this phone, so it works offline and asks nobody.
 */
@Singleton
class SwapSongs @Inject constructor(private val trackDao: TrackDao, private val tagDao: TrackTagDao) {

    /** For [pick]'s place among [picks]; [out] are songs that must not come back, [avoid] artists left out. Null when nothing fits. */
    suspend fun own(pick: Pick, picks: List<Pick>, out: List<Pick>, avoid: List<String> = emptyList()): Pick? {
        val not = (picks + out).mapTo(HashSet()) { it.key }
        val rows = (picks + out).mapNotNullTo(HashSet()) { it.trackId }
        val leftOut = LeftOut(avoid)
        val inIt = picks.groupingBy { it.artist.lowercase() }.eachCount()
        fun fits(t: TrackEntity) = t.id !in rows && "${t.title.lowercase()}|${t.artist.lowercase()}" !in not && t.artist !in leftOut &&
            MadeForYou.owned(listOf(t))?.mine == true

        // The song's own tags first; with none, what the rest of the playlist is mostly tagged.
        val tags = pick.trackId?.let { tagDao.getByTrack(it) }.orEmpty().sortedByDescending { it.weight }.map { it.tag }.distinct().take(TAGS)
            .ifEmpty {
                tagDao.getByTracks(picks.filter { !it.isNew }.mapNotNull { it.trackId }).groupBy { it.tag }.entries
                    .sortedByDescending { (_, of) -> of.sumOf { it.weight.toDouble() } }.map { it.key }.take(TAGS)
            }
        if (tags.isNotEmpty()) {
            val ids = tagDao.getTrackIdsByTags(tags).filter { it !in rows }.take(LOOKED_AT)
            val byId = trackDao.getByIds(ids).associateBy { it.id }
            // In order of how much they share; a few of the best, so two swaps in a row don't always give the same song.
            val near = ids.mapNotNull(byId::get).filter(::fits).sortedBy { inIt[it.artist.lowercase()] ?: 0 }.take(CHOICE)
            near.randomOrNull()?.let { t ->
                val shared = tagDao.getByTrack(t.id).filter { it.tag in tags }.maxByOrNull { it.weight }?.tag ?: tags.first()
                return t.pick("Yours, and $shared too.")
            }
        }
        return trackDao.getMostPlayed(LOOKED_AT).first().filter(::fits).take(CHOICE).randomOrNull()?.let { it.pick("One you play a lot.") }
    }

    private fun TrackEntity.pick(why: String) = Pick(
        title, artist, why, isNew = false, trackId = id,
        art = albumArtPath?.takeIf(String::isNotBlank) ?: albumArtUrl?.takeIf(String::isNotBlank),
    )

    private companion object {
        const val TAGS = 4
        const val LOOKED_AT = 300
        const val CHOICE = 6
    }
}
