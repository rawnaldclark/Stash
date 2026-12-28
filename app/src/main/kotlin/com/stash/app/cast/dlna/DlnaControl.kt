package com.stash.app.cast.dlna

import com.stash.core.media.cast.CastMedia
import java.io.IOException
import java.io.StringReader
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import okhttp3.HttpUrl
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.SAXException

/** Descriptions and SOAP replies both come from unauthenticated peers on the LAN. */
internal fun parseDlnaXml(xml: String): Document {
    // Android's parser doesn't implement all the JAXP feature flags. UPnP has no use for DTDs.
    if ("<!DOCTYPE" in xml) throw IOException("Unexpected DTD")
    try {
        val builder = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
        }.newDocumentBuilder()
        builder.setEntityResolver { _, _ -> throw SAXException("Unexpected external entity") }
        return builder.parse(InputSource(StringReader(xml.removePrefix("\uFEFF"))))
    } catch (e: SAXException) {
        throw IOException("Invalid UPnP XML", e)
    }
}

internal data class TransportInfo(val state: String, val url: String?, val positionMs: Long?, val durationMs: Long?)
internal data class SpeakerVolume(val level: Float, val muted: Boolean)

/** Instance 0 is the renderer's default player. All calls are blocking and serialized by DlnaRemote. */
internal class DlnaControl(
    private val renderer: DlnaRenderer,
    private val post: (HttpUrl, String, String) -> String = { url, action, body -> DlnaHttp.request(url, action, body) },
) {
    // At connection time ERROR_OCCURRED can belong to a previous controller's track.
    fun checkConnection() { transport("GetTransportInfo").state() }

    private fun Element.state() = field("CurrentTransportState") ?: throw IOException("Missing transport state")

    fun read(): TransportInfo {
        val response = transport("GetTransportInfo")
        val info = transport("GetPositionInfo")
        return TransportInfo(
            if (response.field("CurrentTransportStatus") == "ERROR_OCCURRED") "ERROR_OCCURRED" else response.state(),
            info.field("TrackURI")?.takeUnless { it == "NOT_IMPLEMENTED" },
            parseTime(info.field("RelTime")),
            parseTime(info.field("TrackDuration"))?.takeIf { it > 0 },
        )
    }

    fun load(media: CastMedia) {
        // DIDL-Lite is itself XML text inside the SOAP argument. Escape the two layers separately.
        val metadata = buildString {
            append("""<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" """)
            append("""xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">""")
            append("""<item id="0" parentID="-1" restricted="1">""")
            append("<dc:title>${escape(media.title ?: "Stash")}</dc:title>")
            media.artist?.let { append("<upnp:artist>${escape(it)}</upnp:artist>") }
            media.album?.let { append("<upnp:album>${escape(it)}</upnp:album>") }
            append("<upnp:class>object.item.audioItem.musicTrack</upnp:class>")
            append("""<res protocolInfo="http-get:*:${escape(media.contentType)}:DLNA.ORG_OP=01" """)
            if (media.durationMs > 0) append("""duration="${time(media.durationMs)}" """)
            append(">${escape(media.url)}</res></item></DIDL-Lite>")
        }
        transport(
            "SetAVTransportURI",
            "<CurrentURI>${escape(media.url)}</CurrentURI><CurrentURIMetaData>${escape(metadata)}</CurrentURIMetaData>",
        )
    }

    fun play() { transport("Play", "<Speed>1</Speed>") }
    fun pause() { transport("Pause") }
    fun stop() { transport("Stop") }

    fun seek(positionMs: Long) {
        transport("Seek", "<Unit>REL_TIME</Unit><Target>${time(positionMs)}</Target>")
    }

    fun volume(): SpeakerVolume? {
        val service = renderer.rendering ?: return null
        val level = send(service, "GetVolume", MASTER).field("CurrentVolume")?.toIntOrNull() ?: return null
        val muted = send(service, "GetMute", MASTER).field("CurrentMute")
        return SpeakerVolume(level.coerceIn(0, 100) / 100f, muted == "1" || muted.equals("true", true))
    }

    fun setVolume(percent: Int) {
        renderer.rendering?.let { send(it, "SetVolume", "$MASTER<DesiredVolume>${percent.coerceIn(0, 100)}</DesiredVolume>") }
    }

    fun setMuted(muted: Boolean) {
        renderer.rendering?.let { send(it, "SetMute", "$MASTER<DesiredMute>${if (muted) 1 else 0}</DesiredMute>") }
    }

    private fun transport(action: String, arguments: String = "") = send(renderer.transport, action, arguments)

    private fun send(service: DlnaService, action: String, arguments: String): Element {
        val body = """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
            <s:Body><u:$action xmlns:u="${service.type}"><InstanceID>0</InstanceID>$arguments</u:$action></s:Body>
            </s:Envelope>
        """.trimIndent()
        val xml = post(service.url, "${service.type}#$action", body)
        val reply = parseDlnaXml(xml).getElementsByTagNameNS("*", "${action}Response")
        return reply.item(0) as? Element ?: throw IOException("Unexpected UPnP response")
    }

    private fun Element.field(name: String): String? =
        getElementsByTagNameNS("*", name).item(0)?.textContent?.trim()?.takeIf { it.isNotEmpty() }

    private fun escape(value: String): String = value.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;")

    private fun time(ms: Long): String {
        val seconds = ms.coerceAtLeast(0) / 1000
        return String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    }

    private fun parseTime(value: String?): Long? {
        val parts = value?.substringBefore('.')?.split(':') ?: return null
        if (parts.size != 3) return null
        val h = parts[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val m = parts[1].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
        val s = parts[2].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
        return (h * 3600L + m * 60L + s) * 1000
    }

    private companion object {
        const val MASTER = "<Channel>Master</Channel>"
    }
}
