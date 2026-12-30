package com.stash.core.addons

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import org.junit.Test

/** The optional album, disc and loudness fields a Tidal add-on sends: read when well formed, dropped (never the song) when not. */
class AddonValidatorTidalExtrasTest {

    private fun track(extra: String) =
        Json.parseToJsonElement("""{"id":"td:1","title":"T","artist":"A"$extra}""")

    @Test fun `well formed numbers are read`() {
        val t = AddonValidator.track(track(""","trackNumber":3,"volumeNumber":2"""), "")
        assertThat(t.trackNumber).isEqualTo(3)
        assertThat(t.volumeNumber).isEqualTo(2)
    }

    @Test fun `a malformed number is dropped and the song kept`() {
        val t = AddonValidator.track(track(""","trackNumber":"3","volumeNumber":-1"""), "")
        assertThat(t.id).isEqualTo("td:1")
        assertThat(t.trackNumber).isNull()
        assertThat(t.volumeNumber).isNull()
    }

    @Test fun `a malformed album extra is dropped and the album kept`() {
        val a = AddonValidator.album(
            Json.parseToJsonElement(
                """{"id":"td:9","title":"Al","artist":"A","volumeCount":"two","trackCount":1.5,"complete":"yes","tracks":[]}""",
            ),
        )
        assertThat(a.title).isEqualTo("Al")
        assertThat(a.volumeCount).isNull()
        assertThat(a.trackCount).isNull()
        assertThat(a.complete).isNull()
    }

    private fun stream(extra: String) = AddonValidator.streamInfo(
        Json.parseToJsonElement("""{"url":"https://cdn.example/a.flac","manifest":"none","tier":"lossless","cors":false$extra}"""),
    )

    @Test fun `how loud the song is comes with its stream`() {
        val s = stream(""","replayGain":-10.1,"peakAmplitude":0.901468""")
        assertThat(s.replayGain).isEqualTo(-10.1)
        assertThat(s.peakAmplitude).isEqualTo(0.901468)
        assertThat(stream("").replayGain).isNull()
        assertThat(stream("").peakAmplitude).isNull()
    }

    @Test fun `a malformed loudness is dropped and the stream kept`() {
        for (junk in listOf(""""loud"""", """{}""", """[1]""", "true", "null")) {
            val s = stream(",\"replayGain\":$junk,\"peakAmplitude\":$junk")
            assertThat(s.url).isEqualTo("https://cdn.example/a.flac")
            assertThat(s.replayGain).isNull()
            assertThat(s.peakAmplitude).isNull()
        }
    }
}
