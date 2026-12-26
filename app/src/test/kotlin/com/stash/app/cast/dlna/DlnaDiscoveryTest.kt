package com.stash.app.cast.dlna

import java.net.InetAddress
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaDiscoveryTest {
    private val sender = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 12))
    private val location = "http://10.0.0.12:49152/upnp/description.xml".toHttpUrl()

    private fun reply(url: String) =
        "HTTP/1.1 200 OK\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\nLoCaTiOn: $url\r\n\r\n"

    @Test fun `only the responding renderer can serve the description`() {
        val valid = reply(location.toString())
        assertEquals(location, DlnaDiscovery.location(valid, sender))
        assertNull(DlnaDiscovery.location(valid.replace("200", "404"), sender))
        assertNull(DlnaDiscovery.location(valid.replace("MediaRenderer", "MediaServer"), sender))
        assertNull(DlnaDiscovery.location(reply("http://10.0.0.13/description.xml"), sender))
        assertNull(DlnaDiscovery.location(reply("http://speaker.local/description.xml"), sender))
        assertNull(DlnaDiscovery.location(reply("http://10.0.0.12@10.0.0.13/device"), sender))
        assertNull(DlnaDiscovery.location(reply("http://1.2.3.4/device"), InetAddress.getByAddress(byteArrayOf(1, 2, 3, 4))))
    }

    private val description = """
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
            <friendlyName> Kitchen &amp; Hall </friendlyName>
            <UDN>uuid:my-renderer</UDN>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:AVTransport:2</serviceType>
                <controlURL>control/AVTransport1</controlURL>
              </service>
              <service>
                <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                <controlURL>/upnp/control/RenderingControl1</controlURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()

    @Test fun `relative service URLs respect the description path and an optional URLBase`() {
        val device = requireNotNull(DlnaDiscovery.describe(location, description))
        assertEquals("Kitchen & Hall", device.name)
        assertEquals("uuid:my-renderer", device.id)
        assertEquals("urn:schemas-upnp-org:service:AVTransport:2", device.transport.type)
        assertEquals("http://10.0.0.12:49152/upnp/control/AVTransport1", device.transport.url.toString())
        val withBase = description.replace("<device>", "<URLBase>http://10.0.0.12:9000/base/</URLBase><device>")
        val based = requireNotNull(DlnaDiscovery.describe(location, withBase))
        assertEquals("http://10.0.0.12:9000/base/control/AVTransport1", based.transport.url.toString())
        assertEquals("http://10.0.0.12:9000/upnp/control/RenderingControl1", based.rendering?.url.toString())
    }

    @Test fun `no requests can escape the responder via service or base URLs`() {
        val foreign = description.replace("<device>", "<URLBase>http://10.0.0.13/</URLBase><device>")
        assertNull(DlnaDiscovery.describe(location, foreign))
        for (target in listOf("//10.0.0.13/av", "http://localhost/av", "http://user@10.0.0.12/av", "https://10.0.0.12/av")) {
            assertNull(DlnaDiscovery.describe(location, description.replace("control/AVTransport1", target)))
        }
        val optional = description.replace("/upnp/control/RenderingControl1", "//10.0.0.13/volume")
        assertNull(requireNotNull(DlnaDiscovery.describe(location, optional)).rendering)
    }

    @Test fun `a different device or one without AVTransport is not a target`() {
        assertNull(DlnaDiscovery.describe(location, description.replace("MediaRenderer", "MediaServer")))
        assertNull(DlnaDiscovery.describe(location, description.replace("AVTransport", "ConnectionManager")))
    }

    @Test fun `a missed reply is tolerated and duplicate announcements refresh a single listing`() {
        val device = requireNotNull(DlnaDiscovery.describe(location, description))
        val listings = DlnaDiscovery.Listings()
        val local = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))
        listings.beginSearch(local, 0)
        listings.announce(location, device, 0)
        listings.announce(location.resolve("/another.xml")!!, device, 0)
        listings.beginSearch(local, 8_000)
        assertEquals(listOf(device), listings.speakers())
        listings.announce(location, device, 8_000)
        listings.beginSearch(local, 21_000)
        assertEquals(mapOf(location to device), listings.descriptions())
        listings.beginSearch(local, 29_000)
        assertTrue(listings.speakers().isEmpty())
        listings.announce(location, device, 30_000)
        listings.beginSearch(null, 31_000)
        assertTrue(listings.speakers().isEmpty())
    }
}
