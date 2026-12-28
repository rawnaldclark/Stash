package com.stash.app.cast.dlna

import com.stash.core.media.cast.CastMedia
import com.stash.core.media.cast.CastStatus.IdleReason
import com.stash.core.media.cast.CastStatus.PlayerState
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DlnaRemoteTest {
    private val url = "http://192.168.1.25:8000/token/m/1"
    private val song = CastMedia("a#1", url, "audio/flac", "Live <A> & B", "Björk", null, null, 30_000)
    private var state = "STOPPED"
    private var transportStatus = "OK"
    private var seconds = 0
    private var track = url
    private var lost = false
    private val actions = mutableListOf<String>()
    private fun service(name: String) = DlnaService(
        "urn:schemas-upnp-org:service:$name:1", "http://192.168.1.9:49152/upnp/control/${name}1".toHttpUrl(),
    )
    private val renderer = DlnaRenderer("uuid:1", "Speaker", service("AVTransport"), service("RenderingControl"))
    private var onRequest: (String) -> Unit = {}

    private val control = DlnaControl(renderer) { endpoint, action, body ->
        assertTrue(endpoint.encodedPath.endsWith(action.substringBefore('#').split(':')[3] + "1"))
        val verb = action.substringAfter('#')
        actions.add(verb)
        onRequest(verb)
        val xml = parseDlnaXml(body)
        fun arg(name: String) = xml.getElementsByTagName(name).item(0).textContent
        assertEquals("0", arg("InstanceID"))
        val result = when (verb) {
            "SetAVTransportURI" -> {
                track = arg("CurrentURI")
                val metadata = parseDlnaXml(arg("CurrentURIMetaData"))
                assertEquals(song.title, metadata.getElementsByTagNameNS("*", "title").item(0).textContent)
                assertEquals(track, metadata.getElementsByTagNameNS("*", "res").item(0).textContent)
                assertTrue(arg("CurrentURIMetaData").contains("audio/flac"))
                state = "STOPPED"
                ""
            }
            "GetTransportInfo" -> "<CurrentTransportState>$state</CurrentTransportState>" +
                "<CurrentTransportStatus>$transportStatus</CurrentTransportStatus>"
            "GetPositionInfo" -> "<TrackURI>$track</TrackURI><RelTime>00:00:$seconds.0</RelTime><TrackDuration>00:00:30</TrackDuration>"
            "GetVolume" -> "<CurrentVolume>7</CurrentVolume>"
            "GetMute" -> "<CurrentMute>0</CurrentMute>"
            "SetVolume" -> { assertEquals("12", arg("DesiredVolume")); "" }
            "Seek" -> {
                assertEquals("REL_TIME", arg("Unit"))
                seconds = arg("Target").substringAfterLast(':').toInt()
                ""
            }
            "Play" -> { state = "PLAYING"; "" }
            "Pause" -> { state = "PAUSED_PLAYBACK"; "" }
            "Stop" -> { state = "STOPPED"; "" }
            else -> error(verb)
        }
        """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>
            <u:${verb}Response xmlns:u="${action.substringBefore('#')}">$result</u:${verb}Response>
        </s:Body></s:Envelope>"""
    }

    private fun TestScope.remote() = DlnaRemote(
        backgroundScope, control, StandardTestDispatcher(testScheduler), { currentTime },
    ) { lost = true }

    @Test fun `a paused handoff stays silent until play and seeks once`() = runTest {
        val remote = remote()
        remote.load(song, 7_000, false)
        runCurrent()
        assertFalse("Play" in actions)
        assertFalse("SetVolume" in actions)
        assertEquals(PlayerState.PAUSED, remote.status.playerState)
        remote.play()
        runCurrent()
        assertEquals(7_000L, remote.status.positionMs)
        assertEquals(1, actions.count { it == "Seek" })
        assertEquals(0.07f, remote.status.volume)
        remote.pause()
        runCurrent()
        assertEquals(PlayerState.PAUSED, remote.status.playerState)
        remote.seekTo(18_000)
        remote.setVolume(0.11f)
        remote.setVolume(0.12f)
        runCurrent()
        assertEquals(18_000L, remote.status.positionMs)
        assertEquals(1, actions.count { it == "SetVolume" })
        remote.release()
        runCurrent()
        assertEquals("Stop", actions.last())
    }

    @Test fun `a completed track advances once even when the renderer resets position`() = runTest {
        val remote = remote()
        var finished = 0
        remote.addListener { if (remote.status.idleReason == IdleReason.FINISHED) finished++ }
        seconds = 29
        remote.load(song, 0, true)
        runCurrent()
        state = "STOPPED"
        seconds = 0
        advanceTimeBy(4_000)
        assertEquals(1, finished)
        assertEquals(song.contentId, remote.status.contentId)
        assertFalse(remote.playNext())
    }

    @Test fun `a skip supersedes an in-flight reply and a foreign track is left alone`() = runTest {
        val remote = remote()
        val second = song.copy(url = "$url/2", contentId = "b#2")
        onRequest = { if (it == "GetPositionInfo") { onRequest = {}; remote.load(second, 0, true) } }
        remote.load(song, 0, true)
        runCurrent()
        assertEquals("b#2", remote.status.contentId)
        assertEquals(second.url, track)
        track = "http://other/track"
        advanceTimeBy(1_100)
        assertTrue(lost)
        remote.release()
        runCurrent()
        assertFalse("Stop" in actions)
    }

    @Test fun `a speaker going away cannot hold the session forever`() = runTest {
        val remote = remote()
        remote.load(song, 0, true)
        runCurrent()
        onRequest = { throw IOException() }
        advanceTimeBy(4_000)
        assertTrue(lost)
        assertEquals(IdleReason.NONE, remote.status.idleReason)
    }

    @Test fun `disconnect while setting the URL never starts the song`() = runTest {
        val remote = remote()
        onRequest = { if (it == "SetAVTransportURI") remote.release() }
        remote.load(song, 0, true)
        runCurrent()
        assertFalse("Play" in actions)
    }

    @Test fun `a failed pause does not leave our song playing on disconnect`() = runTest {
        val remote = remote()
        remote.load(song, 0, true)
        runCurrent()
        onRequest = { if (it == "Pause") throw IOException() }
        remote.pause()
        runCurrent()
        assertEquals(IdleReason.ERROR, remote.status.idleReason)
        remote.release()
        runCurrent()
        assertEquals("Stop", actions.last())
    }

    @Test fun `a previous track error allows a new connection but a fresh error does not advance`() = runTest {
        transportStatus = "ERROR_OCCURRED"
        control.checkConnection()
        val remote = remote()
        remote.load(song, 0, true)
        runCurrent()
        assertEquals(IdleReason.ERROR, remote.status.idleReason)
    }

    @Test fun `XML never resolves a document type`() {
        assertThrows(IOException::class.java) {
            parseDlnaXml("""<!DOCTYPE root [<!ENTITY a "value">]><root>&a;</root>""")
        }
    }
}
