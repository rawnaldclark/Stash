package com.stash.data.download.lossless.soulseek.protocol.server

import com.stash.data.download.lossless.soulseek.protocol.MessageReader
import com.stash.data.download.lossless.soulseek.protocol.MessageWriter

/**
 * Server code 18 (ConnectToPeer).
 *
 * The server relays this when a peer wants an indirect connection. Its arrival tells us the
 * peer could not reach us directly and expects us to dial *out* to it — the fallback that
 * makes peer connections work behind NAT. See PRD D11.
 */
object ConnectToPeer {

    const val CODE = 18L

    /**
     * Builds an outgoing indirect-connection request.
     *
     * Sent before dialling a peer directly: the server relays the intent to them, which is what
     * the documented modern connection order starts with. Skipping it means the peer is never
     * told we are coming.
     */
    fun request(token: Long, username: String, connectionType: String): ByteArray =
        MessageWriter()
            .writeUInt32(token)
            .writeString(username)
            .writeString(connectionType)
            .toByteArray()

    fun parse(body: ByteArray): PeerAddress {
        val reader = MessageReader(body)

        val username = reader.readString()
        val connectionType = reader.readString()
        val ip = reader.readUInt32()
        val port = reader.readUInt32()
        val token = reader.readUInt32()
        val isPrivileged = reader.readBool()

        // Obfuscation fields are part of the message but we do not support obfuscated
        // connections, so they are read only to stay in sync — and tolerantly, in case an
        // older server omits them.
        if (reader.remaining >= 8) {
            reader.readUInt32()
            reader.readUInt32()
        }

        return PeerAddress(
            username = username,
            connectionType = connectionType,
            ip = ip,
            port = port,
            token = token,
            isPrivileged = isPrivileged,
        )
    }
}

/**
 * Renders a packed uint32 IPv4 address.
 *
 * The wire stores it little-endian — Nicotine+ reverses the four bytes before `inet_ntoa` — so
 * the uint32's most significant byte is the first octet.
 */
internal fun formatIpv4(ip: Long): String =
    listOf(24, 16, 8, 0).joinToString(".") { ((ip ushr it) and 0xFF).toString() }

/** A peer's address, as relayed by the server. */
data class PeerAddress(
    val username: String,
    /** `P`, `F` or `D`. */
    val connectionType: String,
    /** IPv4 address packed into a uint32. */
    val ip: Long,
    val port: Long,
    /** Echo this in the [com.stash.data.download.lossless.soulseek.protocol.peer.PeerInit] PierceFireWall reply. */
    val token: Long,
    val isPrivileged: Boolean,
) {
    /** Dotted-quad form, for dialling. */
    fun ipAddress(): String = formatIpv4(ip)
}
