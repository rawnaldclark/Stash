package com.stash.app.cast.dlna

import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okio.Buffer
import okio.BufferedSource
import okio.buffer
import okio.sink
import okio.source

/** A SOAP fault can explain which action the speaker doesn't support. Never log the body. */
internal class DlnaHttpException(val status: Int, val response: String) : IOException("DLNA HTTP $status")

/**
 * UPnP descriptions and control use plain HTTP. Keep the app's HTTPS policy intact: one direct
 * connection to the private IPv4 address verified by [DlnaDiscovery], no DNS, proxy or redirects.
 * The deadline covers the whole exchange, including a speaker that trickles its reply.
 */
internal object DlnaHttp {
    private const val MAX_XML = 256 * 1024L
    private val actionName = Regex("urn:schemas-upnp-org:service:(AVTransport|RenderingControl):[1-9][0-9]*#[A-Za-z][A-Za-z0-9]*")

    fun address(url: HttpUrl): InetAddress? {
        if (url.scheme != "http" || url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) return null
        val parts = url.host.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        parts.forEachIndexed { index, part ->
            val octet = part.toIntOrNull() ?: return null
            if (octet !in 0..255 || octet.toString() != part) return null
            bytes[index] = octet.toByte()
        }
        return InetAddress.getByAddress(bytes).takeIf { it.isSiteLocalAddress }
    }

    fun request(url: HttpUrl, action: String? = null, body: String? = null): String = request(action) {
        exchange(Socket(Proxy.NO_PROXY), url, action, body)
    }

    // Some connections close a byte short of Content-Length. Discard the partial XML.
    // Retry a read on a fresh connection, never replay a command that might have succeeded.
    internal fun request(action: String?, exchange: () -> String): String = try {
        exchange()
    } catch (e: EOFException) {
        if (action != null && action.substringAfter('#') !in READ_ACTIONS) throw e
        exchange()
    }

    private val READ_ACTIONS = setOf("GetTransportInfo", "GetPositionInfo", "GetVolume", "GetMute")

    internal fun exchange(socket: Socket, url: HttpUrl, action: String?, body: String?): String = try {
        socket.use {
            val host = address(url) ?: invalid()
            if ((body == null) != (action == null) || (action != null && !actionName.matches(action))) invalid()
            val path = url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
            if (path.length > MAX_XML || (body?.length ?: 0) > MAX_XML) invalid()
            val method = if (body == null) "GET" else "POST"
            val packet = Buffer()
                .writeUtf8("$method $path HTTP/1.1\r\nHost: ${url.host}:${url.port}\r\nConnection: close\r\n")
            if (body == null) {
                packet.writeUtf8("\r\n")
            } else {
                val bytes = body.toByteArray()
                packet.writeUtf8("Content-Type: text/xml; charset=\"utf-8\"\r\nSOAPAction: \"$action\"\r\n")
                    .writeUtf8("Content-Length: ${bytes.size}\r\n\r\n").write(bytes)
            }
            if (packet.size > MAX_XML) invalid()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
            socket.connect(InetSocketAddress(host, url.port), 1_500)
            val sink = socket.sink()
            sink.timeout().deadlineNanoTime(deadline)
            sink.write(packet, packet.size)
            sink.flush()
            val source = socket.source().buffer()
            source.timeout().deadlineNanoTime(deadline)
            readResponse(source)
        }
    } catch (fault: DlnaHttpException) {
        throw fault
    } catch (_: EOFException) {
        throw EOFException("Incomplete DLNA response")
    } catch (_: SecurityException) {
        throw IOException("DLNA network access denied")
    } catch (_: IOException) {
        // Socket errors can include the LAN endpoint and parser exceptions can include response bytes.
        throw IOException("DLNA request failed")
    }

    private fun readResponse(input: BufferedSource): String {
        var headerBudget = 16 * 1024L // includes chunk framing and trailers
        fun line(): String {
            val end = input.indexOf('\n'.code.toByte(), 0, headerBudget)
            if (end < 0) invalid()
            headerBudget -= end + 1
            return input.readUtf8(end + 1).trimEnd('\r', '\n')
        }

        val status = line().split(' ', limit = 3)
        if (status.first() !in listOf("HTTP/1.0", "HTTP/1.1")) invalid()
        val code = status.getOrNull(1)?.toIntOrNull()?.takeIf { it in 200..599 } ?: invalid()
        var length: Long? = null
        var chunked = false
        while (true) {
            val header = line()
            if (header.isEmpty()) break
            val value = header.substringAfter(':').trim()
            when (header.substringBefore(':').trim().lowercase()) {
                "content-length" -> {
                    if (length != null || chunked) invalid()
                    length = value.toLongOrNull()?.takeIf { it in 0..MAX_XML } ?: invalid()
                }
                "transfer-encoding" -> {
                    if (length != null || chunked || !value.equals("chunked", ignoreCase = true)) invalid()
                    chunked = true
                }
            }
        }
        val xml = when {
            code == 204 -> ""
            length != null -> input.readUtf8(length)
            chunked -> {
                val body = Buffer()
                while (true) {
                    val size = line().substringBefore(';').trim().toLongOrNull(16) ?: invalid()
                    if (size !in 0..(MAX_XML - body.size)) invalid()
                    if (size == 0L) break
                    input.readFully(body, size)
                    if (line().isNotEmpty()) invalid()
                }
                while (line().isNotEmpty()) {
                    // Skip trailers within the same framing budget.
                }
                body.readUtf8()
            }
            else -> {
                if (input.request(MAX_XML + 1)) invalid()
                input.readUtf8()
            }
        }
        if (code !in 200..299) throw DlnaHttpException(code, xml)
        return xml
    }

    private fun invalid(): Nothing = throw IOException("Invalid DLNA exchange")
}
