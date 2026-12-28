package com.stash.app.cast.dlna

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaHttpTest {
    private val url = "http://192.168.1.23:49152/upnp/control/AVTransport1?instance=0".toHttpUrl()
    private val action = "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI"

    @Test fun `only literal private speaker addresses are accepted`() {
        for (host in listOf("10.0.0.1", "172.16.0.1", "172.31.255.2", "192.168.1.1")) {
            assertEquals(host, DlnaHttp.address("http://$host/media".toHttpUrl())?.hostAddress)
        }
        val rejected = listOf(
            "example.org", "127.0.0.1", "[::1]", "169.254.1.2", "172.32.0.1", "10.0.0.256",
            "192.168.001.001", "10.1", "10.0.0.1.example.org", "user:pass@10.0.0.1", "8.8.8.8",
        )
        for (host in rejected) {
            assertNull(host, DlnaHttp.address("http://$host/".toHttpUrl()))
        }
        assertNull(DlnaHttp.address("https://10.0.0.1/".toHttpUrl()))
        assertNull(DlnaHttp.address("http://10.0.0.1/#fragment".toHttpUrl()))
    }

    @Test fun `a GET uses the origin path and accepts close framed HTTP 1 0`() {
        val (request, xml) = exchange("HTTP/1.0 200 OK\r\n\r\n<root/>")
        assertEquals("GET /upnp/control/AVTransport1?instance=0 HTTP/1.1\r\nHost: 192.168.1.23:49152\r\nConnection: close\r\n\r\n", request)
        assertEquals("<root/>", xml)
    }

    @Test fun `a SOAP request quotes the action and counts UTF8 bytes in both directions`() {
        val title = "<title>Été</title>"
        val (request, xml) = exchange("HTTP/1.1 200 OK\r\nTransfer-Encoding: Chunked\r\n\r\n" +
            "3;one=two\r\nabc\r\n2\r\né\r\n0\r\nX-End: yes\r\n\r\n", action, title)
        assertTrue(request.startsWith("POST /upnp/control/AVTransport1?instance=0 HTTP/1.1\r\n"))
        assertTrue(request.contains("SOAPAction: \"$action\"\r\n"))
        assertTrue(request.contains("Content-Type: text/xml; charset=\"utf-8\"\r\n"))
        assertTrue(request.endsWith("Content-Length: ${title.toByteArray().size}\r\n\r\n$title"))
        assertEquals("abcé", xml)
    }

    @Test fun `an invalid SOAP action is rejected before connecting`() {
        val socket = object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) = error("Unexpected connection")
        }
        assertThrows(IOException::class.java) {
            DlnaHttp.exchange(socket, url, "$action\r\nUnexpected: header", "<request/>")
        }
    }

    @Test fun `a SOAP error keeps its body out of diagnostics and a redirect is terminal`() {
        for (code in listOf(302, 500)) {
            val failure = assertThrows(DlnaHttpException::class.java) {
                exchange("HTTP/1.1 $code Error\r\nLocation: http://example.org/\r\nContent-Length: 8\r\n\r\n<fault/>", action, "<request/>")
            }
            assertEquals(code, failure.status)
            assertEquals("<fault/>", failure.response)
            assertFalse(failure.toString().contains("<fault/>"))
        }
    }

    @Test fun `a truncated reply is retried once only for reads`() {
        for (verb in listOf(null, "GetVolume", "GetTransportInfo", "GetPositionInfo", "GetMute", "Play", "SetAVTransportURI")) {
            var requests = 0
            val soap = verb?.let { "${action.substringBefore('#')}#$it" }
            val read = verb == null || verb.startsWith("Get")
            fun readReply(): String {
                requests++
                val value = if (requests == 1) "<ok/" else "<ok/>"
                return exchange("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\n$value").second
            }
            if (read) assertEquals("<ok/>", DlnaHttp.request(soap, ::readReply))
            else assertThrows(IOException::class.java) { DlnaHttp.request(soap, ::readReply) }
            assertEquals(if (read) 2 else 1, requests)
        }
    }

    @Test fun `reject framing conflicts truncation and oversized messages`() {
        for (reply in listOf(
            "Content-Length: 40\r\n\r\nshort",
            "Content-Length: 1\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
            "Content-Length: 5000000\r\n\r\n",
            "Transfer-Encoding: chunked\r\n\r\n100000\r\n",
            "Transfer-Encoding: chunked\r\n\r\n1\r\nAB\r\n0\r\n\r\n",
            "X: " + "x".repeat(17_000) + "\r\n\r\n",
            "\r\n" + "x".repeat(262_145),
        )) {
            assertThrows(IOException::class.java) { exchange("HTTP/1.1 200 OK\r\n$reply") }
        }
    }

    /** Connect the production exchange to this test's loopback listener without relaxing its address policy. */
    private fun exchange(reply: String, action: String? = null, body: String? = null): Pair<String, String> {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val request = FutureTask {
                server.accept().use { peer ->
                    peer.soTimeout = 3_000
                    peer.getOutputStream().write(reply.toByteArray())
                    peer.shutdownOutput()
                    peer.getInputStream().readBytes().toString(Charsets.UTF_8)
                }
            }
            thread(isDaemon = true) { request.run() }
            val socket = object : Socket() {
                override fun connect(endpoint: SocketAddress, timeout: Int) {
                    assertEquals(url.host, (endpoint as InetSocketAddress).address.hostAddress)
                    assertEquals(url.port, endpoint.port)
                    super.connect(server.localSocketAddress, timeout)
                }
            }
            val xml = DlnaHttp.exchange(socket, url, action, body)
            return request.get(3, TimeUnit.SECONDS) to xml
        }
    }
}
