package com.stash.app.cast.dlna

import com.stash.core.media.cast.CastMediaServer
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.w3c.dom.Element

internal data class DlnaService(val type: String, val url: HttpUrl)

internal data class DlnaRenderer(
    val id: String,
    val name: String,
    val transport: DlnaService,
    val rendering: DlnaService?,
)

/** Active discovery only while Play on is open. M-SEARCH replies arrive by unicast on the sending socket. */
internal class DlnaDiscovery {
    /** Cache descriptions by location, but show one choice per device even if it announces several URLs. */
    internal class Listings {
        private data class Seen(val renderer: DlnaRenderer, val atMs: Long)
        private val known = mutableMapOf<HttpUrl, Seen>()
        private var previous: InetAddress? = null

        fun descriptions() = known.mapValues { it.value.renderer }
        fun speakers() = known.values.map { it.renderer }.distinctBy { it.id }.sortedBy { it.name.lowercase() }

        fun announce(url: HttpUrl, renderer: DlnaRenderer, now: Long) {
            known[url] = Seen(renderer, now)
        }

        fun beginSearch(local: InetAddress?, now: Long) {
            if (previous != local) known.clear()
            previous = local
            // Tolerate a missed UDP reply, but don't leave a powered-off speaker in a sheet kept open.
            known.values.removeAll { now - it.atMs >= 20_000 }
        }
    }

    fun scan(): Flow<List<DlnaRenderer>> = flow {
        val listings = Listings()
        while (currentCoroutineContext().isActive) {
            val local = (CastMediaServer.lanAddress() as? Inet4Address)?.takeIf { it.isSiteLocalAddress }
            listings.beginSearch(local, nowMs())
            emit(listings.speakers())
            if (local != null) {
                search(local, listings.descriptions()).collect { (url, renderer) ->
                    listings.announce(url, renderer, nowMs())
                    emit(listings.speakers())
                }
            }
            delay(5_000)
        }
    }.flowOn(Dispatchers.IO).distinctUntilChanged()

    private fun search(local: Inet4Address, known: Map<HttpUrl, DlnaRenderer>): Flow<Pair<HttpUrl, DlnaRenderer>> = channelFlow {
        try {
            MulticastSocket(InetSocketAddress(local, 0)).use { socket ->
                socket.networkInterface = NetworkInterface.getByInetAddress(local) ?: return@channelFlow
                socket.timeToLive = 1
                socket.soTimeout = 200
                val destination = InetAddress.getByName("239.255.255.250")
                val buffer = ByteArray(4096)
                val seen = mutableSetOf<HttpUrl>()
                repeat(2) {
                    if (!isActive || seen.size >= MAX_DESCRIPTIONS) return@channelFlow
                    socket.send(DatagramPacket(SEARCH, SEARCH.size, destination, 1900))
                    val deadline = nowMs() + 1_100
                    while (isActive && nowMs() < deadline && seen.size < MAX_DESCRIPTIONS) {
                        val reply = DatagramPacket(buffer, buffer.size)
                        try {
                            socket.receive(reply)
                        } catch (_: SocketTimeoutException) {
                            continue
                        }
                        if (reply.address == local || reply.length == buffer.size) continue
                        val headers = String(buffer, 0, reply.length, Charsets.US_ASCII)
                        val url = location(headers, reply.address) ?: continue
                        if (!seen.add(url)) continue
                        // Keep receiving while a speaker serves its description. One slow speaker can't block the list.
                        launch {
                            val renderer = known[url] ?: try {
                                describe(url, DlnaHttp.request(url))
                            } catch (_: IOException) {
                                null
                            } catch (_: SecurityException) {
                                null
                            }
                            if (renderer != null) send(url to renderer)
                        }
                    }
                }
            }
        } catch (_: IOException) {
            // A lost interface is retried on the next search.
        } catch (_: SecurityException) {
            // Local network access can be disabled. Other outputs remain usable.
        }
    }

    companion object {
        private const val MAX_DESCRIPTIONS = 16
        private const val RENDERER = "urn:schemas-upnp-org:device:MediaRenderer"
        private val SEARCH = (
            "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n" +
                "MAN: \"ssdp:discover\"\r\nMX: 1\r\nST: $RENDERER:1\r\n\r\n"
        ).toByteArray(Charsets.US_ASCII)

        private fun nowMs() = System.nanoTime() / 1_000_000

        private fun String.matchesType(type: String): Boolean {
            val version = substringAfterLast(':')
            return substringBeforeLast(':') == type && version.isNotEmpty() &&
                version.first() != '0' && version.all { it in '0'..'9' }
        }

        internal fun location(reply: String, sender: InetAddress): HttpUrl? {
            val lines = reply.lineSequence().takeWhile { it.isNotBlank() }.iterator()
            if (!lines.hasNext() || !lines.next().startsWith("HTTP/1.1 200 ")) return null
            var renderer = false
            var location: HttpUrl? = null
            for (line in lines) {
                val value = line.substringAfter(':').trim()
                when (line.substringBefore(':').trim().lowercase()) {
                    "st" -> renderer = value.matchesType(RENDERER)
                    "location" -> location = value.toHttpUrlOrNull()
                }
            }
            return location?.takeIf { renderer && DlnaHttp.address(it) == sender }
        }

        /** Both URLBase and controlURL are supplied by the device. Neither can move a request to a different host. */
        internal fun describe(location: HttpUrl, xml: String): DlnaRenderer? {
            val address = DlnaHttp.address(location) ?: return null
            val doc = parseDlnaXml(xml)
            val base = doc.documentElement.value("URLBase")?.let {
                it.toHttpUrlOrNull()?.takeIf { url -> DlnaHttp.address(url) == address } ?: return null
            } ?: location
            val devices = doc.getElementsByTagNameNS("*", "device")
            for (i in 0 until devices.length) {
                val device = devices.item(i) as Element
                if (device.value("deviceType")?.matchesType(RENDERER) != true) continue
                val name = device.value("friendlyName")?.take(128) ?: continue
                val id = device.value("UDN")?.takeIf { it.length <= 256 } ?: continue
                val services = device.children("serviceList").firstOrNull() ?: continue
                fun service(kind: String): DlnaService? {
                    for (entry in services.children("service")) {
                        val type = entry.value("serviceType") ?: continue
                        if (!type.matchesType("urn:schemas-upnp-org:service:$kind")) continue
                        val url = entry.value("controlURL")?.let { base.resolve(it) } ?: continue
                        if (DlnaHttp.address(url) == address) return DlnaService(type, url)
                    }
                    return null
                }
                val transport = service("AVTransport") ?: continue
                return DlnaRenderer(id, name, transport, service("RenderingControl"))
            }
            return null
        }

        private fun Element.children(name: String): Sequence<Element> =
            generateSequence(firstChild) { it.nextSibling }.filterIsInstance<Element>().filter { it.localName == name }

        private fun Element.value(name: String): String? =
            children(name).firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }
    }
}
