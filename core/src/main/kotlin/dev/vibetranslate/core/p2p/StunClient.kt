package dev.vibetranslate.core.p2p

import dev.vibetranslate.core.glossary.P2pNetworkDirectory
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.SecureRandom

/**
 * Zero-dependency pure-JDK RFC 5389 STUN Binding client.
 * Discovers the NAT-mapped public `(ip, port)` of an existing UDP [DatagramSocket]
 * using domestic China (Xiaomi, Tencent, Bilibili, Douyu) & global (Cloudflare, Google) STUN servers.
 */
object StunClient {

    private const val STUN_BINDING_REQUEST = 0x0001
    private const val STUN_BINDING_SUCCESS = 0x0101
    private const val MAGIC_COOKIE = 0x2112A442
    private const val ATTR_MAPPED_ADDRESS = 0x0001
    private const val ATTR_XOR_MAPPED_ADDRESS = 0x0020

    private val random = SecureRandom()

    data class MappedAddress(
        val host: String,
        val port: Int,
        val stunProvider: String,
    )

    fun buildBindingRequest(transactionId: ByteArray = ByteArray(12).also { random.nextBytes(it) }): Pair<ByteArray, ByteArray> {
        require(transactionId.size == 12) { "STUN transactionId must be 12 bytes" }
        val buf = ByteArray(20)
        // Type: Binding Request (0x0001)
        buf[0] = ((STUN_BINDING_REQUEST ushr 8) and 0xFF).toByte()
        buf[1] = (STUN_BINDING_REQUEST and 0xFF).toByte()
        // Message Length: 0
        buf[2] = 0
        buf[3] = 0
        // Magic Cookie: 0x2112A442
        buf[4] = ((MAGIC_COOKIE ushr 24) and 0xFF).toByte()
        buf[5] = ((MAGIC_COOKIE ushr 16) and 0xFF).toByte()
        buf[6] = ((MAGIC_COOKIE ushr 8) and 0xFF).toByte()
        buf[7] = (MAGIC_COOKIE and 0xFF).toByte()
        System.arraycopy(transactionId, 0, buf, 8, 12)
        return buf to transactionId
    }

    fun parseBindingResponse(
        data: ByteArray,
        length: Int,
        expectedTxId: ByteArray,
        providerLabel: String = "",
    ): MappedAddress? {
        if (length < 20) return null
        val msgType = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        if (msgType != STUN_BINDING_SUCCESS) return null

        val cookie = ((data[4].toInt() and 0xFF) shl 24) or
            ((data[5].toInt() and 0xFF) shl 16) or
            ((data[6].toInt() and 0xFF) shl 8) or
            (data[7].toInt() and 0xFF)
        if (cookie != MAGIC_COOKIE) return null

        for (i in 0 until 12) {
            if (data[8 + i] != expectedTxId[i]) return null
        }

        val msgLen = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val end = minOf(length, 20 + msgLen)
        var offset = 20
        var fallbackMapped: MappedAddress? = null

        while (offset + 4 <= end) {
            val attrType = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
            val attrLen = ((data[offset + 2].toInt() and 0xFF) shl 8) or (data[offset + 3].toInt() and 0xFF)
            val valStart = offset + 4
            if (valStart + attrLen > end) break

            if (attrType == ATTR_XOR_MAPPED_ADDRESS && attrLen >= 8) {
                val parsed = decodeAddress(data, valStart, attrLen, xorWithCookie = true, txId = expectedTxId, providerLabel)
                if (parsed != null) return parsed
            } else if (attrType == ATTR_MAPPED_ADDRESS && attrLen >= 8 && fallbackMapped == null) {
                fallbackMapped = decodeAddress(data, valStart, attrLen, xorWithCookie = false, txId = expectedTxId, providerLabel)
            }

            // STUN attributes are padded to 4-byte boundaries
            val paddedLen = (attrLen + 3) and 3.inv()
            offset = valStart + paddedLen
        }
        return fallbackMapped
    }

    /**
     * Queries STUN endpoints sequentially (China domestic first, then global) on [socket] until
     * one responds with a valid public IP/port mapping. Never throws.
     */
    fun discoverPublicEndpoint(
        socket: DatagramSocket,
        endpoints: List<P2pNetworkDirectory.StunEndpoint> =
            P2pNetworkDirectory.CHINA_STUN_SERVERS + P2pNetworkDirectory.GLOBAL_STUN_SERVERS,
        timeoutPerServerMs: Int = 900,
    ): MappedAddress? {
        val prevTimeout = runCatching { socket.soTimeout }.getOrDefault(0)
        try {
            socket.soTimeout = timeoutPerServerMs
            val recvBuf = ByteArray(512)
            for (ep in endpoints) {
                val found = runCatching {
                    val addr = InetAddress.getByName(ep.host)
                    val (reqBytes, txId) = buildBindingRequest()
                    socket.send(DatagramPacket(reqBytes, reqBytes.size, addr, ep.port))
                    val pkt = DatagramPacket(recvBuf, recvBuf.size)
                    socket.receive(pkt)
                    parseBindingResponse(pkt.data, pkt.length, txId, "${ep.provider} (${ep.host})")
                }.getOrNull()
                if (found != null) return found
            }
            return null
        } finally {
            runCatching { socket.soTimeout = prevTimeout }
        }
    }

    private fun decodeAddress(
        data: ByteArray,
        offset: Int,
        attrLen: Int,
        xorWithCookie: Boolean,
        txId: ByteArray,
        providerLabel: String,
    ): MappedAddress? {
        val family = data[offset + 1].toInt() and 0xFF
        val rawPort = ((data[offset + 2].toInt() and 0xFF) shl 8) or (data[offset + 3].toInt() and 0xFF)
        val port = if (xorWithCookie) rawPort xor ((MAGIC_COOKIE ushr 16) and 0xFFFF) else rawPort
        if (port !in 1..65535) return null

        val cookieBytes = byteArrayOf(
            ((MAGIC_COOKIE ushr 24) and 0xFF).toByte(),
            ((MAGIC_COOKIE ushr 16) and 0xFF).toByte(),
            ((MAGIC_COOKIE ushr 8) and 0xFF).toByte(),
            (MAGIC_COOKIE and 0xFF).toByte(),
        )

        return when (family) {
            0x01 -> { // IPv4
                if (attrLen < 8) return null
                val ipBytes = ByteArray(4) { i ->
                    val b = data[offset + 4 + i]
                    if (xorWithCookie) (b.toInt() xor cookieBytes[i].toInt()).toByte() else b
                }
                val ip = InetAddress.getByAddress(ipBytes).hostAddress
                MappedAddress(ip, port, providerLabel)
            }
            0x02 -> { // IPv6
                if (attrLen < 20) return null
                val mask = cookieBytes + txId
                val ipBytes = ByteArray(16) { i ->
                    val b = data[offset + 4 + i]
                    if (xorWithCookie) (b.toInt() xor mask[i].toInt()).toByte() else b
                }
                val ip = InetAddress.getByAddress(ipBytes).hostAddress
                MappedAddress(ip, port, providerLabel)
            }
            else -> null
        }
    }
}
