package com.stash.data.download.preview

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.stash.core.auth.TokenManager
import com.stash.data.download.ytdlp.YtDlpManager
import com.stash.data.ytmusic.AudioStream
import com.stash.data.ytmusic.InnerTubeClient
import com.stash.data.ytmusic.InnerTubeVariant
import io.mockk.coEvery
import io.mockk.coInvoke
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Test

/** How loud YouTube says a song is comes with the player answer its stream is found in: no request more. */
class PreviewUrlExtractorLevelTest {

    private fun answer(format: String = "", config: String = "", status: String = "OK") = Json.parseToJsonElement(
        """{"playabilityStatus":{"status":"$status"},$config"streamingData":{"adaptiveFormats":[""" +
            """{"mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","bitrate":130000,"loudnessDb":9.9,"url":"https://rr1.googlevideo.com/videoplayback?id=2"},""" +
            """{"mimeType":"audio/webm; codecs=\"opus\"","bitrate":140000,$format"url":"https://rr1.googlevideo.com/videoplayback?id=1"}]}}""",
    ).jsonObject

    private fun lufs(response: JsonObject): Float? {
        val formats = (response["streamingData"]!!.jsonObject["adaptiveFormats"] as kotlinx.serialization.json.JsonArray).map { it.jsonObject }
        return PreviewUrlExtractor.levelIn(response, PreviewUrlExtractor.selectBestAudioFormat(formats))?.lufs
    }

    @Test fun `the encoding that plays says how loud it is`() {
        val config = """"playerConfig":{"audioConfig":{"loudnessDb":3.0,"perceptualLoudnessDb":-11.0,"enablePerFormatLoudness":true}},"""
        assertThat(lufs(answer(format = """"loudnessDb":-2.04,""", config = config))).isWithin(0.001f).of(-16.04f)
    }

    @Test fun `without its word the song's counts`() {
        assertThat(lufs(answer(config = """"playerConfig":{"audioConfig":{"loudnessDb":5.3}},"""))).isWithin(0.001f).of(-8.7f)
    }

    @Test fun `a client that got no loudness, or an odd one, says nothing`() {
        assertThat(lufs(answer())).isNull()
        for (odd in listOf(""""playerConfig":{},""", """"playerConfig":[],""", """"playerConfig":{"audioConfig":[]},""", """"playerConfig":{"audioConfig":{"loudnessDb":"loud"}},""", """"playerConfig":null,""")) {
            assertThat(lufs(answer(config = odd))).isNull()
        }
    }

    private val innerTube: InnerTubeClient = mockk()
    private val tailProbe: AudioUrlTailProbe = mockk()
    private val extractor = PreviewUrlExtractor(
        context = mockk<Context>(relaxed = true),
        ytDlpManager = mockk<YtDlpManager>(relaxed = true),
        tokenManager = mockk<TokenManager>(relaxed = true),
        innerTubeClient = innerTube,
        tailProbe = tailProbe,
    )

    private fun answers(response: JsonObject) = coEvery { innerTube.playerForAudio("dQw4w9WgXcQ", captureLambda()) } coAnswers {
        lambda<suspend (JsonObject, String?) -> String?>().coInvoke(response, null)?.let { AudioStream(it, response, InnerTubeVariant.IOS) }
    }

    @Test fun `it is there once the stream is found`() = runTest {
        answers(answer(format = """"loudnessDb":6.0,"""))
        coEvery { tailProbe.servesFullFile(any(), any()) } returns true
        assertThat(extractor.statedLevel("dQw4w9WgXcQ")).isNull()

        extractor.extractStreamUrl("dQw4w9WgXcQ", allowYtDlp = false)

        assertThat(extractor.statedLevel("dQw4w9WgXcQ")!!.lufs).isEqualTo(-8f)
    }

    @Test fun `it is there too when the answer's own address won't play, for the stream yt-dlp finds`() = runTest {
        answers(answer(format = """"loudnessDb":6.0,"""))
        coEvery { tailProbe.servesFullFile(any(), any()) } returns false

        runCatching { extractor.extractStreamUrl("dQw4w9WgXcQ", allowYtDlp = false) }

        assertThat(extractor.statedLevel("dQw4w9WgXcQ")!!.lufs).isEqualTo(-8f)
    }
}
