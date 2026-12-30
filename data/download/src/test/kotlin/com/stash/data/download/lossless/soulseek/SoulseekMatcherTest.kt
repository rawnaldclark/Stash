package com.stash.data.download.lossless.soulseek

import org.junit.Assert.assertEquals
import org.junit.Test

class SoulseekMatcherTest {
    private fun file(path: String, seconds: Long? = 200, user: String = "u", free: Boolean = true, bits: Long? = 16) =
        SoulseekFile(user, path, 30_000_000, seconds, 44_100, bits, free, 0, 1)

    private fun score(path: String, seconds: Long? = 200, title: String = "One More Time") =
        SoulseekMatcher.confidence("Daft Punk", title, 200_000, file(path, seconds))

    @Test fun `name and length`() =
        assertEquals(0.9f, score("m\\Daft Punk\\Discovery\\01 - One More Time.flac"))

    @Test fun `name only when the peer gives no length`() =
        assertEquals(0.75f, score("m\\Daft Punk\\01 One More Time.flac", seconds = null))

    @Test fun `another recording, artist, length or format is refused`() {
        assertEquals(0f, score("m\\Daft Punk\\One More Time (Live).flac"))
        assertEquals(0f, score("m\\Someone\\One More Time.flac"))
        assertEquals(0f, score("m\\Daft Punk\\One More Time.flac", seconds = 320))
        assertEquals(0f, score("m\\Daft Punk\\One More Time.mp3"))
    }

    @Test fun `a remaster tail in the asked title does not have to be in the file name`() =
        assertEquals(0.9f, score("m\\Daft Punk\\One More Time.flac", title = "One More Time - 2011 Remaster"))

    @Test fun `free slot first, one file a peer, CD tier leaves out hi-res`() {
        val path = "m\\Daft Punk\\One More Time.flac"
        val files = listOf(
            file(path, user = "queued", free = false),
            file(path, user = "free"),
            file(path, user = "free"),
            file(path, user = "hires", bits = 24),
        )
        val ranked = SoulseekMatcher.rank("Daft Punk", "One More Time", 200_000, files, cdOnly = true)
        assertEquals(listOf("free", "queued"), ranked.map { it.first.username })
    }
}
