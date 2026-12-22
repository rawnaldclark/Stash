package com.stash.data.ytmusic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure enum/config assertions for [InnerTubeVariant] and the audio-variant
 * attempt order. Locks the proven-working IOS request shape (www host,
 * current version, numeric client-name id, keyless) so a future edit that
 * regresses any of those facts breaks the build rather than the fast lane.
 */
class InnerTubeVariantTest {

    @Test fun ios_uses_www_host_and_current_version() {
        val ios = InnerTubeVariant.IOS
        assertEquals("21.02.3", ios.clientVersion)
        assertEquals("https://www.youtube.com/youtubei/v1", ios.apiBase)
        assertEquals("5", ios.clientNameId)
        assertFalse(ios.sendsApiKey)
    }

    @Test fun web_remix_stays_on_music_host_and_sends_key() {
        val web = InnerTubeVariant.WEB_REMIX
        assertEquals("https://music.youtube.com/youtubei/v1", web.apiBase)
        assertEquals("67", web.clientNameId)
        assertTrue(web.sendsApiKey)
    }

    /**
     * ANDROID_VR is the client yt-dlp pins (`player_client=android_vr`) to get a
     * direct itag-251 URL with no PO token, no m3u8 manifest and no signature
     * solve — the URLs this app streams today are android_vr URLs, minted the
     * slow way through a Python process. It must be tried on the www host as
     * client 28, the same transport shape that made IOS work.
     */
    @Test fun android_vr_uses_www_host_as_client_28_keyless() {
        val vr = InnerTubeVariant.ANDROID_VR
        assertEquals("https://www.youtube.com/youtubei/v1", vr.apiBase)
        assertEquals("28", vr.clientNameId)
        assertFalse(vr.sendsApiKey)
    }

    /**
     * 2026-12-22: VISIONOS 0.1 is refused (HTTP 400) for one visitor id in ten, and an old iPad build of IOS for all.
     * These two served whole files, and are what yt-dlp asks as.
     */
    @Test fun the_two_clients_that_serve_whole_files_ask_as_yt_dlp_does() {
        val vision = InnerTubeVariant.VISIONOS
        assertEquals("1.02", vision.clientVersion)
        assertEquals("101", vision.clientNameId)
        assertEquals("RealityDevice17,1", vision.extraClientFields["deviceModel"])
        val producer = InnerTubeVariant.IOS_PRODUCER
        assertEquals("0.147.945", producer.clientVersion)
        assertEquals("92", producer.clientNameId)
        listOf(vision, producer).forEach {
            assertEquals("https://www.youtube.com/youtubei/v1", it.apiBase)
            assertFalse(it.sendsApiKey)
        }
    }

    @Test fun audio_variant_order_tries_the_clients_that_serve_whole_files_first() {
        assertEquals(
            listOf(InnerTubeVariant.VISIONOS, InnerTubeVariant.IOS_PRODUCER, InnerTubeVariant.ANDROID_VR, InnerTubeVariant.IOS),
            InnerTubeClient.AUDIO_VARIANT_ORDER,
        )
    }
}
