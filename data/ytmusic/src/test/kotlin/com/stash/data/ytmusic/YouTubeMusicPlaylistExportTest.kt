package com.stash.data.ytmusic

import com.stash.data.ytmusic.YouTubeExportMiss.Why
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/** Issue #1111: a Stash playlist made on YouTube Music. */
class YouTubeMusicPlaylistExportTest {
    private val client = mock<InnerTubeClient>()

    private fun id(n: Int) = "v" + n.toString().padStart(10, '0')

    private fun signedIn(on: Boolean = true) = runBlocking<Unit> { whenever(client.isSignedIn()).thenReturn(on) }

    @Test fun `known videos are kept, others searched, and songs with no match listed back`() = runBlocking<Unit> {
        signedIn()
        whenever(client.searchCanonicalLookup("Air", "La femme d'argent", null))
            .thenReturn(CanonicalLookup.Found(CanonicalMatch(id(2), null, "La femme d'argent", "Air", 429.0)))
        whenever(client.searchCanonicalLookup("Nobody", "Unknown song", null)).thenReturn(CanonicalLookup.NoMatch)
        whenever(client.createPlaylist(any(), any(), any(), any())).thenReturn(PlaylistEdit.Done("PLx"))
        val missing = YouTubeExportSong("Nobody", "Unknown song")
        val songs = listOf(
            YouTubeExportSong("Radiohead", "Paranoid Android", youtubeId = id(1)),
            YouTubeExportSong("Air", "La femme d'argent"),
            missing,
        )
        var progress = 0
        val r = YouTubeMusicPlaylistExport(client).export("Road trip", songs) { done, _ -> progress = maxOf(progress, done) }
        assertEquals(YouTubeMusicExportResult.Created("PLx", added = 2, listOf(YouTubeExportMiss(missing, Why.NOT_FOUND))), r)
        assertEquals(3, progress)
        verify(client).createPlaylist(eq("Road trip"), any(), eq(listOf(id(1), id(2))), any())
        verify(client, never()).searchCanonicalLookup(eq("Radiohead"), any(), anyOrNull())
        assertEquals("https://music.youtube.com/playlist?list=PLx", (r as YouTubeMusicExportResult.Created).url)
    }

    @Test fun `a long playlist is made with the first 50 and the rest added 50 at a time, each video once`() = runBlocking<Unit> {
        signedIn()
        whenever(client.createPlaylist(any(), any(), any(), any())).thenReturn(PlaylistEdit.Done("PLx"))
        whenever(client.addToPlaylist(any(), any())).thenReturn(PlaylistEdit.Done("PLx"), PlaylistEdit.Failed)
        val songs = (1..120).map { YouTubeExportSong("A", "T$it", youtubeId = id(it)) } + YouTubeExportSong("A", "again", youtubeId = id(1))
        val r = YouTubeMusicPlaylistExport(client).export("Big", songs) as YouTubeMusicExportResult.Created
        val created = argumentCaptor<List<String>>()
        verify(client).createPlaylist(any(), any(), created.capture(), any())
        assertEquals((1..50).map(::id), created.firstValue)
        val added = argumentCaptor<List<String>>()
        verify(client, org.mockito.kotlin.times(2)).addToPlaylist(eq("PLx"), added.capture())
        assertEquals((51..100).map(::id), added.firstValue)
        assertEquals((101..120).map(::id), added.secondValue)
        // The second add failed: its 20 songs are named, not hidden.
        assertEquals(100, r.added)
        assertEquals((101..120).map { YouTubeExportMiss(songs[it - 1], Why.FAILED) }, r.missing)
    }

    @Test fun `songs past YouTube's limit are left out and said`() = runBlocking<Unit> {
        signedIn()
        whenever(client.createPlaylist(any(), any(), any(), any())).thenReturn(PlaylistEdit.Done("PLx"))
        whenever(client.addToPlaylist(any(), any())).thenReturn(PlaylistEdit.Done("PLx"))
        val songs = (1..5_003).map { YouTubeExportSong("A", "T$it", youtubeId = id(it)) }
        val r = YouTubeMusicPlaylistExport(client).export("Everything", songs) as YouTubeMusicExportResult.Created
        verify(client, org.mockito.kotlin.times(99)).addToPlaylist(any(), any())
        assertEquals(5_000, r.added)
        assertEquals(songs.takeLast(3).map { YouTubeExportMiss(it, Why.PAST_LIMIT) }, r.missing)
    }

    @Test fun `a song whose search got no answer isn't called not found`() = runBlocking<Unit> {
        signedIn()
        whenever(client.searchCanonicalLookup("Air", "Sexy Boy", null)).thenReturn(CanonicalLookup.Failed)
        whenever(client.searchCanonicalLookup("Nobody", "Unknown song", null)).thenReturn(CanonicalLookup.NoMatch)
        whenever(client.createPlaylist(any(), any(), any(), any())).thenReturn(PlaylistEdit.Done("PLx"))
        val unanswered = YouTubeExportSong("Air", "Sexy Boy")
        val unknown = YouTubeExportSong("Nobody", "Unknown song")
        val r = YouTubeMusicPlaylistExport(client).export("Road trip", listOf(unanswered, unknown, YouTubeExportSong("A", "B", id(1))))
        val missing = listOf(YouTubeExportMiss(unanswered, Why.FAILED), YouTubeExportMiss(unknown, Why.NOT_FOUND))
        assertEquals(YouTubeMusicExportResult.Created("PLx", added = 1, missing), r)
    }

    @Test fun `signed out makes nothing and searches nothing`() = runBlocking<Unit> {
        signedIn(false)
        val r = YouTubeMusicPlaylistExport(client).export("Road trip", listOf(YouTubeExportSong("Air", "Sexy Boy")))
        assertEquals(YouTubeMusicExportResult.NotSignedIn, r)
        verify(client, never()).searchCanonicalLookup(any(), any(), anyOrNull())
        verify(client, never()).createPlaylist(any(), any(), any(), any())
    }

    @Test fun `when every search fails no playlist is made, and no song is called not found`() = runBlocking<Unit> {
        signedIn()
        whenever(client.searchCanonicalLookup(any(), any(), anyOrNull())).thenReturn(CanonicalLookup.Failed)
        val songs = listOf(YouTubeExportSong("Air", "Sexy Boy"), YouTubeExportSong("Air", "Playground Love"))
        val r = YouTubeMusicPlaylistExport(client).export("Road trip", songs)
        assertEquals(YouTubeMusicExportResult.NothingMatched(songs.map { YouTubeExportMiss(it, Why.FAILED) }), r)
        verify(client, never()).createPlaylist(any(), any(), any(), any())
    }

    @Test fun `a create that fails, or is refused without songs too, is a failure`() = runBlocking<Unit> {
        signedIn()
        val songs = listOf(YouTubeExportSong("Air", "Sexy Boy", youtubeId = id(1)))
        whenever(client.createPlaylist(any(), any(), any(), any())).thenReturn(PlaylistEdit.Failed)
        assertEquals(YouTubeMusicExportResult.Failed, YouTubeMusicPlaylistExport(client).export("Road trip", songs))
        // Only a refusal (HTTP 400) is worth asking again without the songs.
        verify(client).createPlaylist(any(), any(), any(), any())
        whenever(client.createPlaylist(any(), any(), any(), any())).thenReturn(PlaylistEdit.Refused)
        assertEquals(YouTubeMusicExportResult.Failed, YouTubeMusicPlaylistExport(client).export("Road trip", songs))
        verify(client).createPlaylist(any(), any(), eq(emptyList()), any())
        verify(client, never()).addToPlaylist(any(), any())
    }

    @Test fun `only an 11-character id counts as a YouTube video`() {
        assertTrue(YouTubeMusicPlaylistExport.isVideoId("dQw4w9WgXcQ"))
        assertTrue(!YouTubeMusicPlaylistExport.isVideoId("spotify:track:abc"))
        assertTrue(!YouTubeMusicPlaylistExport.isVideoId(""))
    }
}
