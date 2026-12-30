package com.stash.core.media.tuning

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Which song the frames belong to, as the renderer and the sink tell it ([SongStreams]). */
class SongStreamsTest {
    private val streams = SongStreams()

    @Test fun `the first song is a fresh start`() {
        streams.onStreamRead(offsetUs = 1_000, key = "1", fresh = true)
        streams.onOutputStream(1_000)
        val song = streams.current
        assertThat(song.key).isEqualTo("1")
        assertThat(song.joined).isFalse()
        assertThat(song.resumed).isFalse()
        assertThat(song.serial).isEqualTo(1)
    }

    @Test fun `the next song is only the current one once the sink is told, not when the renderer reads ahead`() {
        streams.onStreamRead(1_000, "1", fresh = true)
        streams.onOutputStream(1_000)
        streams.onBuffer()

        streams.onStreamRead(181_000, "2", fresh = false) // read ahead, seconds before song 1 ends
        streams.onBuffer()
        assertThat(streams.current.key).isEqualTo("1")

        streams.onOutputStream(181_000) // song 1's last buffer has been handed over
        assertThat(streams.current.key).isEqualTo("2")
        assertThat(streams.current.joined).isTrue() // nothing flushed in between: gapless
        assertThat(streams.current.serial).isEqualTo(2)
    }

    @Test fun `each song keeps its number, also where the recording played for it goes by another name`() {
        streams.onStreamRead(1_000, "1", fresh = true, songId = 1)
        streams.onStreamRead(181_000, "pin:yt:abc", fresh = false, songId = 2)
        streams.onOutputStream(1_000)
        assertThat(streams.current.songId).isEqualTo(1)
        streams.onOutputStream(181_000)
        assertThat(streams.current.songId).isEqualTo(2)
        streams.onStreamRead(362_000, null, fresh = false) // the player couldn't say
        streams.onOutputStream(362_000)
        assertThat(streams.current.songId).isNull()
    }

    @Test fun `a skip is not a join - the sink was emptied`() {
        streams.onStreamRead(1_000, "1", fresh = true)
        streams.onOutputStream(1_000)
        streams.onBuffer()

        streams.onFlush()
        streams.onStreamRead(1_000, "7", fresh = true)
        streams.onOutputStream(1_000)

        assertThat(streams.current.key).isEqualTo("7")
        assertThat(streams.current.joined).isFalse()
    }

    @Test fun `after a seek the offsets start over - the newest stream at an offset is meant`() {
        streams.onStreamRead(1_000, "1", fresh = true)
        streams.onOutputStream(1_000)
        streams.onStreamRead(181_000, "2", fresh = false) // read ahead, never played
        streams.onFlush()
        streams.onStreamRead(1_000, "5", fresh = true, resumed = true) // a seek into song 5

        streams.onOutputStream(1_000)

        assertThat(streams.current.key).isEqualTo("5")
        assertThat(streams.current.resumed).isTrue()
    }

    @Test fun `repeat-one is the same song joined to itself, a new play`() {
        streams.onStreamRead(1_000, "1", fresh = true)
        streams.onOutputStream(1_000)
        streams.onBuffer()
        val first = streams.current.serial

        streams.onStreamRead(181_000, "1", fresh = false)
        streams.onOutputStream(181_000)

        assertThat(streams.current.key).isEqualTo("1")
        assertThat(streams.current.joined).isTrue()
        assertThat(streams.current.serial).isEqualTo(first + 1)
    }

    @Test fun `a seek inside a song changes nothing - nobody announces a stream`() {
        streams.onStreamRead(1_000, "1", fresh = true)
        streams.onOutputStream(1_000)
        streams.onBuffer()
        val before = streams.current

        streams.onPositionReset()
        streams.onFlush()
        streams.onBuffer()

        assertThat(streams.current).isSameInstanceAs(before)
    }

    @Test fun `a position reset over streams read ahead leaves the last of them, as the renderer does`() {
        streams.onStreamRead(1_000, "1", fresh = true)
        streams.onOutputStream(1_000)
        streams.onStreamRead(181_000, "2", fresh = false)

        streams.onPositionReset()

        assertThat(streams.current.key).isEqualTo("2")
        assertThat(streams.current.joined).isFalse()
    }

    @Test fun `a stream nobody read plays as an unnamed song, not as the last one`() {
        streams.onStreamRead(1_000, "1", fresh = true)
        streams.onOutputStream(1_000)
        streams.onOutputStream(999_000)
        assertThat(streams.current.key).isNull()
    }

    // --- the names songs go by ---

    @Test fun `a song goes by its media id, a Listen Together override by the recording it plays`() {
        assertThat(songKey("42", overridesRow = false, youtubeId = "abc", isrc = null)).isEqualTo("42")
        assertThat(songKey("42", overridesRow = true, youtubeId = "abc", isrc = "X1")).isEqualTo("pin:yt:abc")
        assertThat(songKey("42", overridesRow = true, youtubeId = null, isrc = "X1")).isEqualTo("pin:isrc:X1")
        assertThat(songKey("42", overridesRow = true, youtubeId = null, isrc = null)).isNull()
        assertThat(songKey("", overridesRow = false, youtubeId = null, isrc = null)).isNull()
    }

    @Test fun `only a plain media id names a library row - an override never reads or writes its listener's row`() {
        assertThat(trackIdOf("42")).isEqualTo(42L)
        assertThat(trackIdOf("-1203948")).isEqualTo(-1203948L) // a search result's made-up id: no row, but a number
        assertThat(trackIdOf("pin:yt:abc")).isNull()
        assertThat(trackIdOf(null)).isNull()
    }
}
