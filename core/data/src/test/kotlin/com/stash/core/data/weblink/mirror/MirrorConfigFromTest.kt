package com.stash.core.data.weblink.mirror

import com.google.common.truth.Truth.assertThat
import com.stash.core.model.weblink.Hlc
import org.junit.Test

/** The mirror settings' `from` (sync-v1 §5.2): which list of a phone's each of a computer's copies was taken from (#1110). */
class MirrorConfigFromTest {
    private val at = Hlc(1760083200000, 0, "d_P7x2Lk9QwZr4Tn8M")
    private val a = "m_AAAAAAAAAAAAAAAA"
    private val b = "m_BBBBBBBBBBBBBBBB"

    private fun read(playlists: String) = MirrorWire.readConfig(
        """{"kind":"stash-mirror-config","v":1,"at":[1760083200000,0,"d_P7x2Lk9QwZr4Tn8M"],"likes":{"dir":"off"},"plays":{"dir":"off"},"playlists":$playlists}""",
    )

    @Test fun `it is read and written as the other devices have it, and left out when there is none`() {
        val read = read("""{"dir":"both","since":4,"ids":["$a","$b"],"newOnes":true,"from":{"$a":"spotify-37i9dQZF1E35w5OSqpLQLs"}}""")
        assertThat(read.from).containsExactly(a, "spotify-37i9dQZF1E35w5OSqpLQLs")
        assertThat(MirrorWire.configJson(read)).contains(""""from":{"$a":"spotify-37i9dQZF1E35w5OSqpLQLs"}""")
        assertThat(MirrorWire.readConfig(MirrorWire.configJson(read))).isEqualTo(read)
        assertThat(MirrorWire.configJson(read.copy(from = emptyMap()))).doesNotContain("from")
    }

    @Test fun `an entry that isn't a list's id, or for a playlist not chosen, is left out, and anything but an object is none`() {
        assertThat(read("""{"dir":"both","ids":["$a"],"from":{"$a":"spotify:x","$b":"spotify-x"}}""").from).isEmpty()
        assertThat(read("""{"dir":"both","ids":["$a","$b"],"from":{"$a":12,"$b":"spotify-x","bad":"spotify-x"}}""").from).containsExactly(b, "spotify-x")
        assertThat(read("""{"dir":"both","ids":["$a"],"from":["$a"]}""").from).isEmpty()
        assertThat(read("""{"dir":"both","ids":["$a"]}""").from).isEmpty()
    }

    @Test fun `what the last settings read here said stays when newer ones leave it out, while the playlist is chosen`() {
        val before = MirrorConfig(at, ids = listOf(a, b), from = mapOf(a to "spotify-x", b to "youtube-y"))
        val now = MirrorConfig(at.copy(wall = at.wall + 1), ids = listOf(a))
        assertThat(now.keepingFrom(before).from).containsExactly(a, "spotify-x")
        assertThat(now.keepingFrom(null)).isEqualTo(now)
        assertThat(now.copy(from = mapOf(a to "spotify-z")).keepingFrom(before).from).containsExactly(a, "spotify-z")
    }
}
