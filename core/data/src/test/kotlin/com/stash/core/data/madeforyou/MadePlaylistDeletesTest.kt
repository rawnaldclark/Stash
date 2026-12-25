package com.stash.core.data.madeforyou

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.weblink.mirror.MirrorEngine
import com.stash.core.data.weblink.mirror.MirrorStatus
import com.stash.core.model.MusicSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** Deleting a playlist Stash Bot made: only such a one, and as Library removes a playlist, so its songs stay. */
class MadePlaylistDeletesTest {

    private val playlists = mockk<PlaylistDao>()
    private val music = mockk<MusicRepository>(relaxed = true)
    private val mirror = mockk<MirrorEngine>(relaxed = true) {
        every { status } returns MutableStateFlow(MirrorStatus())
    }
    private val deletes = MadePlaylistDeletes(playlists, music, mirror)

    private fun holds(sourceId: String) {
        coEvery { playlists.getById(7L) } returns PlaylistEntity(id = 7L, name = "Low Lamps", source = MusicSource.BOTH, sourceId = sourceId)
    }

    @Test fun `the playlist goes and its songs stay, after the other devices were told`() = runTest {
        holds(MadeForYou.SOURCE_PREFIX + "a1")
        assertThat(deletes.delete(7L)).isTrue()
        coVerifyOrder {
            mirror.beforeDelete(7L, everywhere = false)
            music.removePlaylist(match { it.id == 7L })
        }
        coVerify(exactly = 0) { music.deletePlaylistWithCascade(any(), any()) }
    }

    @Test fun `a playlist Stash Bot didn't make is left alone`() = runTest {
        holds("custom_1")
        assertThat(deletes.delete(7L)).isFalse()
        coVerify(exactly = 0) { mirror.beforeDelete(any(), any()) }
        coVerify(exactly = 0) { music.removePlaylist(any()) }
    }

    @Test fun `one already gone counts as deleted`() = runTest {
        coEvery { playlists.getById(7L) } returns null
        assertThat(deletes.delete(7L)).isTrue()
        coVerify(exactly = 0) { music.removePlaylist(any()) }
    }
}
