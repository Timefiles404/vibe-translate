package dev.vibetranslate.core.p2p

import java.io.ByteArrayOutputStream
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-Kotlin MQTT 3.1.1 minimal binary codec (CONNECT / CONNACK / SUBSCRIBE / PUBLISH / PINGREQ / PINGRESP / DISCONNECT).
 * Zero external MQTT dependencies — works directly over JDK 11+ WebSocket (`subprotocol = "mqtt"`).
 */
object Mqtt311Codec {

    sealed interface DecodedPacket {
        data class ConnAck(val returnCode: Int) : DecodedPacket
        data class Publish(val topic: String, val payload: ByteArray) : DecodedPacket
        data class SubAck(val packetId: Int) : DecodedPacket
        data object PingResp : DecodedPacket
        data class Other(val packetType: Int) : DecodedPacket
    }

    fun encodeConnect(clientId: String, keepAliveSec: Int = 45): ByteArray {
        val varHeaderAndPayload = ByteArrayOutputStream()
        writeUtf8(varHeaderAndPayload, "MQTT") // Protocol Name
        varHeaderAndPayload.write(4) // Protocol Level 4 (3.1.1)
        varHeaderAndPayload.write(0x02) // Connect Flags: Clean Session = 1
        varHeaderAndPayload.write((keepAliveSec ushr 8) and 0xFF)
        varHeaderAndPayload.write(keepAliveSec and 0xFF)
        writeUtf8(varHeaderAndPayload, clientId.take(23))
        return wrapFixedHeader(0x10, varHeaderAndPayload.toByteArray())
    }

    fun encodeSubscribe(packetId: Int, topicFilter: String): ByteArray {
        val body = ByteArrayOutputStream()
        body.write((packetId ushr 8) and 0xFF)
        body.write(packetId and 0xFF)
        writeUtf8(body, topicFilter)
        body.write(0) // QoS 0
        return wrapFixedHeader(0x82, body.toByteArray())
    }

    fun encodePublishQos0(topic: String, payload: ByteArray): ByteArray {
        val body = ByteArrayOutputStream(topic.length + payload.size + 4)
        writeUtf8(body, topic)
        body.write(payload)
        return wrapFixedHeader(0x30, body.toByteArray())
    }

    fun encodePingReq(): ByteArray = byteArrayOf(0xC0.toByte(), 0x00)

    fun encodeDisconnect(): ByteArray = byteArrayOf(0xE0.toByte(), 0x00)

    /**
     * Parses zero or more complete MQTT packets from [buffer], returning `(packets, remainingUnparsedBytes)`.
     */
    fun decodeStream(buffer: ByteArray): Pair<List<DecodedPacket>, ByteArray> {
        val packets = ArrayList<DecodedPacket>()
        var offset = 0
        while (offset + 2 <= buffer.size) {
            val headerByte = buffer[offset].toInt() and 0xFF
            val (remLen, lenBytes) = decodeRemainingLength(buffer, offset + 1) ?: break
            val totalLen = 1 + lenBytes + remLen
            if (offset + totalLen > buffer.size) break

            val bodyStart = offset + 1 + lenBytes
            val packetType = (headerByte ushr 4) and 0x0F
            when (packetType) {
                2 -> { // CONNACK
                    if (remLen >= 2) {
                        packets.add(DecodedPacket.ConnAck(buffer[bodyStart + 1].toInt() and 0xFF))
                    }
                }
                3 -> { // PUBLISH
                    if (remLen >= 2) {
                        val topicLen = ((buffer[bodyStart].toInt() and 0xFF) shl 8) or (buffer[bodyStart + 1].toInt() and 0xFF)
                        val qos = (headerByte ushr 1) and 0x03
                        val afterTopic = bodyStart + 2 + topicLen
                        val payloadStart = afterTopic + if (qos > 0) 2 else 0
                        val packetEnd = bodyStart + remLen
                        if (payloadStart <= packetEnd) {
                            val topic = String(buffer, bodyStart + 2, topicLen, StandardCharsets.UTF_8)
                            val payload = buffer.copyOfRange(payloadStart, packetEnd)
                            packets.add(DecodedPacket.Publish(topic, payload))
                        }
                    }
                }
                9 -> { // SUBACK
                    if (remLen >= 2) {
                        val pid = ((buffer[bodyStart].toInt() and 0xFF) shl 8) or (buffer[bodyStart + 1].toInt() and 0xFF)
                        packets.add(DecodedPacket.SubAck(pid))
                    }
                }
                13 -> packets.add(DecodedPacket.PingResp)
                else -> packets.add(DecodedPacket.Other(packetType))
            }
            offset += totalLen
        }
        val leftover = if (offset < buffer.size) buffer.copyOfRange(offset, buffer.size) else ByteArray(0)
        return packets to leftover
    }

    private fun wrapFixedHeader(firstByte: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(body.size + 5)
        out.write(firstByte)
        var x = body.size
        do {
            var encodedByte = x % 128
            x /= 128
            if (x > 0) encodedByte = encodedByte or 0x80
            out.write(encodedByte)
        } while (x > 0)
        out.write(body)
        return out.toByteArray()
    }

    private fun decodeRemainingLength(data: ByteArray, start: Int): Pair<Int, Int>? {
        var multiplier = 1
        var value = 0
        var count = 0
        while (start + count < data.size && count < 4) {
            val encoded = data[start + count].toInt() and 0xFF
            value += (encoded and 0x7F) * multiplier
            count++
            if ((encoded and 0x80) == 0) return value to count
            multiplier *= 128
        }
        return null
    }

    private fun writeUtf8(out: ByteArrayOutputStream, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        out.write((bytes.size ushr 8) and 0xFF)
        out.write(bytes.size and 0xFF)
        out.write(bytes)
    }
}

/**
 * Lightweight optional MQTT-over-WebSocket signaling client built purely on JDK `HttpClient.WebSocket`.
 * Supports `DIRECT`-first connection with optional system-proxy fallback.
 */
class MqttWebSocketSignalingClient(
    private val brokerUrl: String,
    private val clientId: String,
    private val topic: String,
    private val useDirectOnly: Boolean = true,
    private val onMessage: (ByteArray) -> Unit,
    private val onDisconnected: (String) -> Unit,
) {
    private val packetSeq = AtomicInteger(1)
    private val closed = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val connAckFuture = CompletableFuture<Boolean>()
    private val rxLock = Any()
    private var rxBuffer = ByteArray(0)
    private var frameAccumulator = ByteArrayOutputStream()

    @Volatile
    private var ws: WebSocket? = null

    val isConnected: Boolean get() = connected.get() && !closed.get()

    fun connectBlocking(timeoutMillis: Long = 5_000L): Boolean {
        if (closed.get()) return false
        return runCatching {
            val builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMillis))
            if (useDirectOnly) {
                builder.proxy(ProxySelector.of(null))
            } else {
                builder.proxy(ProxySelector.getDefault())
            }
            val http = builder.build()

            val socket = http.newWebSocketBuilder()
                .subprotocols("mqtt")
                .connectTimeout(Duration.ofMillis(timeoutMillis))
                .buildAsync(URI.create(brokerUrl), WsListener())
                .get(timeoutMillis, TimeUnit.MILLISECONDS)

            ws = socket
            val connectPacket = Mqtt311Codec.encodeConnect(clientId, keepAliveSec = 45)
            socket.sendBinary(ByteBuffer.wrap(connectPacket), true).get(timeoutMillis, TimeUnit.MILLISECONDS)

            val ok = connAckFuture.get(timeoutMillis, TimeUnit.MILLISECONDS)
            if (!ok) {
                close()
                return false
            }

            val subPacket = Mqtt311Codec.encodeSubscribe(packetSeq.getAndIncrement(), topic)
            socket.sendBinary(ByteBuffer.wrap(subPacket), true).get(timeoutMillis, TimeUnit.MILLISECONDS)
            connected.set(true)
            true
        }.getOrElse {
            close()
            false
        }
    }

    fun publish(payload: ByteArray): Boolean {
        val socket = ws ?: return false
        if (!isConnected) return false
        return runCatching {
            val pkt = Mqtt311Codec.encodePublishQos0(topic, payload)
            socket.sendBinary(ByteBuffer.wrap(pkt), true)
            true
        }.getOrDefault(false)
    }

    fun sendPing(): Boolean {
        val socket = ws ?: return false
        if (!isConnected) return false
        return runCatching {
            socket.sendBinary(ByteBuffer.wrap(Mqtt311Codec.encodePingReq()), true)
            true
        }.getOrDefault(false)
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        connected.set(false)
        connAckFuture.complete(false)
        val socket = ws
        ws = null
        if (socket != null) {
            runCatching {
                socket.sendBinary(ByteBuffer.wrap(Mqtt311Codec.encodeDisconnect()), true)
                socket.sendClose(WebSocket.NORMAL_CLOSURE, "bye")
            }
        }
    }

    private inner class WsListener : WebSocket.Listener {
        override fun onBinary(webSocket: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage<*>? {
            val chunk = ByteArray(data.remaining())
            data.get(chunk)
            synchronized(rxLock) {
                frameAccumulator.write(chunk)
                if (last) {
                    val completeFrame = frameAccumulator.toByteArray()
                    frameAccumulator.reset()
                    val combined = ByteArray(rxBuffer.size + completeFrame.size)
                    System.arraycopy(rxBuffer, 0, combined, 0, rxBuffer.size)
                    System.arraycopy(completeFrame, 0, combined, rxBuffer.size, completeFrame.size)

                    val (packets, leftover) = Mqtt311Codec.decodeStream(combined)
                    rxBuffer = leftover
                    for (pkt in packets) {
                        when (pkt) {
                            is Mqtt311Codec.DecodedPacket.ConnAck -> connAckFuture.complete(pkt.returnCode == 0)
                            is Mqtt311Codec.DecodedPacket.Publish -> runCatching { onMessage(pkt.payload) }
                            is Mqtt311Codec.DecodedPacket.SubAck,
                            is Mqtt311Codec.DecodedPacket.PingResp,
                            is Mqtt311Codec.DecodedPacket.Other,
                            -> Unit
                        }
                    }
                }
            }
            webSocket.request(1)
            return null
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String?): CompletionStage<*>? {
            connected.set(false)
            connAckFuture.complete(false)
            if (!closed.get()) {
                onDisconnected("closed($statusCode: ${reason.orEmpty()})")
            }
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            connected.set(false)
            connAckFuture.complete(false)
            if (!closed.get()) {
                onDisconnected(error.message ?: error::class.java.simpleName)
            }
        }
    }
}
