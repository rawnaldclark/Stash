package com.stash.core.data.mix

import com.stash.core.data.db.dao.MixPoolTrack
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.prefs.StreamingPreference
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf

/** The Download switch as a test sees it: Download mode unless [streamOnly]. */
fun streamSwitch(streamOnly: Boolean = false): StreamingPreference =
    mockk { every { enabled } returns flowOf(streamOnly) }

/** A song as a mix reads it while it chooses: the pool's five columns. */
fun TrackEntity.asPool(): MixPoolTrack = MixPoolTrack(id, title, artist, lastfmUserPlaycount, lastfmUserLoved)

/**
 * Gives a mocked [TrackDao] the listener's library the way a mix reads it: five columns of every song
 * ([TrackDao.getMixPoolDownloaded], or the Stream only pool with [streamOnly]) and the whole rows of the songs a
 * mix picked ([TrackDao.getByIds]). The whole rows come back in another order than asked, as SQLite's `IN` may
 * return them, so every test of a mix's order also proves the order is put back.
 */
fun TrackDao.stubLibrary(tracks: List<TrackEntity>, streamOnly: Boolean = false) {
    val pool = tracks.map { it.asPool() }
    if (streamOnly) {
        coEvery { getMixPoolStreamLibrary() } returns pool
    } else {
        coEvery { getMixPoolDownloaded() } returns pool
    }
    val byId = tracks.associateBy { it.id }
    coEvery { getByIds(any()) } answers { firstArg<List<Long>>().sortedDescending().mapNotNull { byId[it] } }
}
