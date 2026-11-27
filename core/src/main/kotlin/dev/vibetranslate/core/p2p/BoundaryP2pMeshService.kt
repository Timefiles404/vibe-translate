package dev.vibetranslate.core.p2p

import dev.vibetranslate.core.boundary.TranslationBoundary
import dev.vibetranslate.core.diag.DiagnosticsEventCategory
import dev.vibetranslate.core.diag.DiagnosticsRecorder
import dev.vibetranslate.core.glossary.P2pNetworkDirectory
import dev.vibetranslate.core.glossary.TermEntry
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class P2pMeshStatus(
    val enabled: Boolean,
    val activeBoundaryId: String?,
    val topicId: String?,
    val connectedBroker: String?,
    val stunMappedSummary: String?,
    val knownPeerCount: Int,
    val directUdpPeerCount: Int,
    val deltasSent: Long,
    val deltasReceived: Long,
    val lastSyncEpochMs: Long,
)

/**
 * Optional, zero-blocking, boundary-isolated P2P Knowledge & Glossary Mesh.
 *
 * Combines:
 * 1. Built-in pure-JDK RFC 5389 STUN (China domestic: Xiaomi/Tencent/Bilibili + Global: Cloudflare/Google)
 * 2. Built-in pure-JDK UDP hole-punching direct peer datagrams (MTU-safe, Ed25519-signed)
 * 3. Built-in pure-JDK MQTT 3.1.1-over-WebSocket public rendezvous & symmetric-NAT relay fallback
 *    (`EMQX China` direct-first -> `EMQX Global` -> `Eclipse Mosquitto`)
 *
 * Guarantees:
 * - Strictly best-effort & optional: network failures never interrupt translation or throw to gameplay.
 * - Strictly isolated by opaque `sha256(boundaryKey)` topic; private singleplayer `world:` saves never join.
 * - Every delta/vote packet is Ed25519-signed and rate-limited per peer.
 */
class BoundaryP2pMeshService(
    private val scope: CoroutineScope,
    val identity: P2pSigningIdentity,
    private val diagnostics: DiagnosticsRecorder? = null,
    private val onRemoteTermMerged: ((TranslationBoundary, String) -> Unit)? = null,
) {
    private data class PeerRecord(
        val peerId: String,
        val udpHost: String,
        val udpPort: Int,
        @Volatile var directReachable: Boolean = false,
        @Volatile var lastSeenMs: Long = System.currentTimeMillis(),
    )

    private val PUNCH_PREFIX = "vtp1:punch:"
    private val PONG_PREFIX = "vtp1:pong:"

    private val enabledFlag = AtomicBoolean(true)
    private val trafficGuard = PeerTrafficGuard()
    private val knownPeers = ConcurrentHashMap<String, PeerRecord>()
    private val deltasSentCount = AtomicLong(0L)
    private val deltasReceivedCount = AtomicLong(0L)
    private val lastSyncMs = AtomicLong(0L)

    @Volatile
    private var activeBoundary: TranslationBoundary? = null

    @Volatile
    private var activeTopicId: String? = null

    @Volatile
    private var connectedBrokerLabel: String? = null

    @Volatile
    private var stunMapped: StunClient.MappedAddress? = null

    @Volatile
    private var udpSocket: DatagramSocket? = null

    @Volatile
    private var signalingClient: MqttWebSocketSignalingClient? = null

    private var meshJob: Job? = null
    private var udpReadJob: Job? = null
    private val lifecycleLock = Any()

    val isEnabled: Boolean get() = enabledFlag.get()

    fun setEnabled(enabled: Boolean): Boolean {
        val prev = enabledFlag.getAndSet(enabled)
        if (!enabled) {
            stopActiveSession()
        } else if (!prev) {
            activeBoundary?.let { attachToBoundary(it) }
        }
        return enabled
    }

    /**
     * Switches the P2P mesh to [boundary]. Automatically stops any previous boundary session.
     * Private singleplayer `world:` and static `pack:` boundaries are ignored cleanly.
     */
    fun attachToBoundary(boundary: TranslationBoundary?) {
        synchronized(lifecycleLock) {
            if (boundary == null || !BoundaryP2pTopic.isEligibleByDefault(boundary.key)) {
                stopActiveSessionLocked()
                activeBoundary = null
                activeTopicId = null
                return
            }

            if (activeBoundary?.key == boundary.key && meshJob?.isActive == true) {
                activeBoundary = boundary
                return
            }

            stopActiveSessionLocked()
            activeBoundary = boundary
            val topicId = BoundaryP2pTopic.topicIdFor(boundary.key)
            activeTopicId = topicId

            if (!enabledFlag.get()) return
            startSessionLocked(boundary, topicId)
        }
    }

    fun shutdown() {
        synchronized(lifecycleLock) {
            stopActiveSessionLocked()
            activeBoundary = null
            activeTopicId = null
        }
    }

    /**
     * Broadcasts a newly added/voted [TermEntry] to peers in the active boundary (direct UDP + signaling topic).
     */
    fun broadcastTermEntry(boundary: TranslationBoundary, termKeyOrDisplay: String) {
        if (!enabledFlag.get()) return
        val topicId = activeTopicId ?: return
        if (activeBoundary?.key != boundary.key) return

        val snap = boundary.crowdsourced.snapshot()
        val entry = snap.entries.firstOrNull {
            it.displayTerm.equals(termKeyOrDisplay, ignoreCase = true) ||
                it.termKey.equals(termKeyOrDisplay.trim().lowercase())
        } ?: return

        scope.launch(Dispatchers.IO) {
            val env = buildSignedEnvelope(
                topicId = topicId,
                type = P2pMessageType.TERM_DELTA,
                termDelta = entry,
            )
            val bytes = P2pEnvelopeCodec.encode(env)
            if (bytes.size > 3800) return@launch
            sendToDirectPeers(bytes)
            signalingClient?.publish(bytes)
            deltasSentCount.incrementAndGet()
            lastSyncMs.set(System.currentTimeMillis())
        }
    }

    /**
     * Opens a local UDP socket and begins accepting signed P2P datagrams (also used directly in unit tests).
     */
    internal fun startLocalUdpSocketForBoundary(boundary: TranslationBoundary): Int {
        synchronized(lifecycleLock) {
            activeBoundary = boundary
            activeTopicId = BoundaryP2pTopic.topicIdFor(boundary.key)
            val sock = DatagramSocket(0)
            sock.soTimeout = 1000
            udpSocket = sock
            startUdpReceiveLoopLocked(sock, activeTopicId!!)
            return sock.localPort
        }
    }

    /**
     * Sends a signed [TermEntry] directly to a known UDP `(host, port)` peer.
     */
    internal fun sendSignedTermDirectUdp(host: String, port: Int, entry: TermEntry): Boolean {
        val sock = udpSocket ?: return false
        val topicId = activeTopicId ?: return false
        val env = buildSignedEnvelope(topicId, P2pMessageType.TERM_DELTA, termDelta = entry)
        val bytes = P2pEnvelopeCodec.encode(env)
        return runCatching {
            sock.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(host), port))
            deltasSentCount.incrementAndGet()
            true
        }.getOrDefault(false)
    }

    fun statusSnapshot(): P2pMeshStatus {
        val mapped = stunMapped
        val maskedStun = if (mapped != null) {
            val parts = mapped.host.split('.')
            val maskedIp = if (parts.size == 4) "${parts[0]}.${parts[1]}.*.*" else "***"
            "$maskedIp:${mapped.port} via ${mapped.stunProvider}"
        } else {
            null
        }
        return P2pMeshStatus(
            enabled = enabledFlag.get(),
            activeBoundaryId = activeBoundary?.key?.id,
            topicId = activeTopicId,
            connectedBroker = connectedBrokerLabel,
            stunMappedSummary = maskedStun,
            knownPeerCount = knownPeers.size,
            directUdpPeerCount = knownPeers.values.count { it.directReachable },
            deltasSent = deltasSentCount.get(),
            deltasReceived = deltasReceivedCount.get(),
            lastSyncEpochMs = lastSyncMs.get(),
        )
    }

    private fun startSessionLocked(boundary: TranslationBoundary, topicId: String) {
        val mqttTopic = BoundaryP2pTopic.mqttTopicFor(boundary.key)
        meshJob = scope.launch(Dispatchers.IO) {
            // 1. Open local UDP socket & perform best-effort China/Global STUN discovery
            val sock = runCatching { DatagramSocket(0).apply { soTimeout = 1000 } }.getOrNull()
            if (sock != null) {
                udpSocket = sock
                val discovered = runCatching { StunClient.discoverPublicEndpoint(sock) }.getOrNull()
                stunMapped = discovered
                if (discovered != null) {
                    diagnostics?.recordEvent(
                        category = DiagnosticsEventCategory.BOUNDARY,
                        level = "INFO",
                        summary = "P2P STUN discovered via ${discovered.stunProvider}",
                    )
                }
                synchronized(lifecycleLock) {
                    if (isActive && udpSocket === sock) {
                        startUdpReceiveLoopLocked(sock, topicId)
                    }
                }
            }

            // 2. Connect optional MQTT-over-WS rendezvous loop with exponential backoff
            var backoffMs = 15_000L
            while (isActive && enabledFlag.get() && activeTopicId == topicId) {
                val client = connectBestSignalingBroker(mqttTopic, topicId)
                if (client != null) {
                    signalingClient = client
                    backoffMs = 15_000L

                    // Announce presence & trigger digest exchange
                    sendHelloAndDigest(boundary, topicId, client)

                    // Keepalive heartbeat loop while connected
                    var ticks = 0
                    while (isActive && enabledFlag.get() && client.isConnected && activeTopicId == topicId) {
                        delay(5_000L)
                        ticks++
                        if (ticks % 7 == 0) { // every 35s
                            client.sendPing()
                        }
                        if (ticks % 36 == 0) { // every 3m prune stale peers
                            val cutoff = System.currentTimeMillis() - 600_000L
                            knownPeers.entries.removeIf { it.value.lastSeenMs < cutoff }
                        }
                    }
                    client.close()
                    if (signalingClient === client) {
                        signalingClient = null
                        connectedBrokerLabel = null
                    }
                }

                if (!isActive || !enabledFlag.get() || activeTopicId != topicId) break
                delay(backoffMs)
                backoffMs = (backoffMs * 2L).coerceAtMost(120_000L)
            }
        }
    }

    private fun connectBestSignalingBroker(mqttTopic: String, topicId: String): MqttWebSocketSignalingClient? {
        val brokers = P2pNetworkDirectory.PUBLIC_SIGNALING_ENDPOINTS.filter { it.protocol == "mqtt-ws" }
        val clientId = "vt_${identity.peerId.removePrefix("peer_").take(14)}"

        // Direct-first pass (China EMQX first, then global)
        for (directOnly in listOf(true, false)) {
            for (ep in brokers) {
                val client = MqttWebSocketSignalingClient(
                    brokerUrl = ep.url,
                    clientId = clientId,
                    topic = mqttTopic,
                    useDirectOnly = directOnly,
                    onMessage = { payload -> handleIncomingBytes(payload, topicId, sourceUdpPeer = null) },
                    onDisconnected = { reason ->
                        if (connectedBrokerLabel?.contains(ep.provider) == true) {
                            connectedBrokerLabel = null
                        }
                        diagnostics?.recordEvent(
                            category = DiagnosticsEventCategory.BOUNDARY,
                            level = "INFO",
                            summary = "P2P signaling disconnected (${ep.provider})",
                            detail = reason,
                        )
                    },
                )
                if (client.connectBlocking(timeoutMillis = 4_500L)) {
                    val mode = if (directOnly) "DIRECT" else "PROXY"
                    connectedBrokerLabel = "${ep.provider} [$mode]"
                    diagnostics?.recordEvent(
                        category = DiagnosticsEventCategory.BOUNDARY,
                        level = "INFO",
                        summary = "P2P mesh joined $topicId via ${ep.provider} ($mode)",
                    )
                    return client
                }
            }
        }
        return null
    }

    private fun startUdpReceiveLoopLocked(sock: DatagramSocket, topicId: String) {
        udpReadJob?.cancel(null)
        udpReadJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(4096)
            while (isActive && !sock.isClosed) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val data = pkt.data.copyOfRange(0, pkt.length)
                    val remoteHost = pkt.address.hostAddress
                    val remotePort = pkt.port

                    if (handleUdpPunchControl(sock, data, remoteHost, remotePort)) continue
                    handleIncomingBytes(data, topicId, sourceUdpPeer = remoteHost to remotePort)
                } catch (_: SocketTimeoutException) {
                    // normal timeout to re-check isActive
                } catch (_: Throwable) {
                    if (sock.isClosed) break
                }
            }
        }
    }

    private fun handleUdpPunchControl(
        sock: DatagramSocket,
        data: ByteArray,
        remoteHost: String,
        remotePort: Int,
    ): Boolean {
        if (data.size > 80) return false
        val text = String(data, StandardCharsets.UTF_8)
        if (text.startsWith(PUNCH_PREFIX)) {
            val remotePeer = text.removePrefix(PUNCH_PREFIX).trim()
            if (remotePeer.isNotEmpty() && remotePeer != identity.peerId) {
                knownPeers[remotePeer] = PeerRecord(remotePeer, remoteHost, remotePort, directReachable = true)
                val pong = "$PONG_PREFIX${identity.peerId}".toByteArray(StandardCharsets.UTF_8)
                runCatching { sock.send(DatagramPacket(pong, pong.size, InetAddress.getByName(remoteHost), remotePort)) }
            }
            return true
        }
        if (text.startsWith(PONG_PREFIX)) {
            val remotePeer = text.removePrefix(PONG_PREFIX).trim()
            if (remotePeer.isNotEmpty() && remotePeer != identity.peerId) {
                knownPeers[remotePeer] = PeerRecord(remotePeer, remoteHost, remotePort, directReachable = true)
            }
            return true
        }
        return false
    }

    private fun handleIncomingBytes(
        bytes: ByteArray,
        expectedTopicId: String,
        sourceUdpPeer: Pair<String, Int>?,
    ) {
        val env = P2pEnvelopeCodec.decode(bytes) ?: return
        if (env.senderPeerId == identity.peerId) return
        if (!P2pEnvelopeCodec.verifyEnvelope(env, expectedTopicId)) return
        if (!trafficGuard.accept(env.senderPeerId, env.packetId, env.type)) return

        val boundary = activeBoundary ?: return

        if (sourceUdpPeer != null) {
            knownPeers[env.senderPeerId] = PeerRecord(
                peerId = env.senderPeerId,
                udpHost = sourceUdpPeer.first,
                udpPort = sourceUdpPeer.second,
                directReachable = true,
                lastSeenMs = System.currentTimeMillis(),
            )
        }

        when (env.type) {
            P2pMessageType.HELLO -> {
                val hello = env.hello ?: return
                val existing = knownPeers[env.senderPeerId]
                val peerRec = PeerRecord(
                    peerId = env.senderPeerId,
                    udpHost = hello.udpHost.ifBlank { existing?.udpHost.orEmpty() },
                    udpPort = if (hello.udpPort in 1..65535) hello.udpPort else (existing?.udpPort ?: 0),
                    directReachable = existing?.directReachable ?: false,
                    lastSeenMs = System.currentTimeMillis(),
                )
                knownPeers[env.senderPeerId] = peerRec

                // Attempt lightweight UDP hole punch if peer announced a STUN endpoint
                if (peerRec.udpHost.isNotBlank() && peerRec.udpPort in 1..65535) {
                    scope.launch(Dispatchers.IO) { attemptUdpHolePunch(peerRec.udpHost, peerRec.udpPort) }
                }

                // Reply with our compact digest so both peers converge cleanly
                scope.launch(Dispatchers.IO) {
                    val digestEnv = buildDigestEnvelope(boundary, expectedTopicId)
                    val encoded = P2pEnvelopeCodec.encode(digestEnv)
                    if (peerRec.directReachable) {
                        sendUdpSingle(peerRec.udpHost, peerRec.udpPort, encoded)
                    } else {
                        signalingClient?.publish(encoded)
                    }
                }
            }

            P2pMessageType.SYNC_DIGEST -> {
                val remoteDigest = env.digest?.termTimestamps ?: return
                val localSnap = boundary.crowdsourced.snapshot()
                val toSend = localSnap.entries
                    .filter { entry ->
                        val remoteTs = remoteDigest[entry.termKey] ?: 0L
                        entry.updatedAtMs > remoteTs
                    }
                    .sortedByDescending { it.updatedAtMs }
                    .take(10)

                if (toSend.isEmpty()) return
                val peerRec = knownPeers[env.senderPeerId]
                scope.launch(Dispatchers.IO) {
                    for (entry in toSend) {
                        val deltaEnv = buildSignedEnvelope(expectedTopicId, P2pMessageType.TERM_DELTA, termDelta = entry)
                        val encoded = P2pEnvelopeCodec.encode(deltaEnv)
                        if (encoded.size > 3800) continue
                        if (peerRec != null && peerRec.directReachable) {
                            sendUdpSingle(peerRec.udpHost, peerRec.udpPort, encoded)
                        } else {
                            signalingClient?.publish(encoded)
                        }
                        deltasSentCount.incrementAndGet()
                        delay(80L)
                    }
                }
            }

            P2pMessageType.TERM_DELTA -> {
                val entry = env.termDelta ?: return
                val merged = boundary.crowdsourced.applyRemoteDelta(entry)
                if (merged) {
                    deltasReceivedCount.incrementAndGet()
                    lastSyncMs.set(System.currentTimeMillis())
                    onRemoteTermMerged?.invoke(boundary, entry.displayTerm)
                }
            }

            P2pMessageType.LORE_FACT -> {
                lastSyncMs.set(System.currentTimeMillis())
            }
        }
    }

    private fun sendHelloAndDigest(
        boundary: TranslationBoundary,
        topicId: String,
        client: MqttWebSocketSignalingClient,
    ) {
        val mapped = stunMapped
        val helloEnv = buildSignedEnvelope(
            topicId = topicId,
            type = P2pMessageType.HELLO,
            hello = HelloPayload(
                udpHost = mapped?.host.orEmpty(),
                udpPort = mapped?.port ?: 0,
                entryCount = boundary.crowdsourced.size(),
                dominantLanguage = boundary.dominantLanguage,
                archetype = boundary.archetype.name,
            ),
        )
        client.publish(P2pEnvelopeCodec.encode(helloEnv))

        if (boundary.crowdsourced.size() > 0) {
            val digestEnv = buildDigestEnvelope(boundary, topicId)
            client.publish(P2pEnvelopeCodec.encode(digestEnv))
        }
    }

    private fun buildDigestEnvelope(boundary: TranslationBoundary, topicId: String): P2pEnvelope {
        val snap = boundary.crowdsourced.snapshot()
        val map = snap.entries
            .sortedByDescending { it.updatedAtMs }
            .take(40)
            .associate { it.termKey to it.updatedAtMs }
        return buildSignedEnvelope(topicId, P2pMessageType.SYNC_DIGEST, digest = SyncDigestPayload(map))
    }

    private fun buildSignedEnvelope(
        topicId: String,
        type: P2pMessageType,
        hello: HelloPayload? = null,
        digest: SyncDigestPayload? = null,
        termDelta: TermEntry? = null,
        loreFact: LoreFactPayload? = null,
    ): P2pEnvelope {
        val unsigned = P2pEnvelope(
            packetId = P2pEnvelopeCodec.newPacketId(),
            topicId = topicId,
            type = type,
            senderPeerId = identity.peerId,
            senderPubKey = identity.publicKeyBase64,
            sentAtMs = System.currentTimeMillis(),
            hello = hello,
            digest = digest,
            termDelta = termDelta,
            loreFact = loreFact,
        )
        return P2pEnvelopeCodec.signEnvelope(identity, unsigned)
    }

    private suspend fun attemptUdpHolePunch(host: String, port: Int) {
        val sock = udpSocket ?: return
        val punch = "$PUNCH_PREFIX${identity.peerId}".toByteArray(StandardCharsets.UTF_8)
        repeat(3) {
            if (sock.isClosed) return
            runCatching {
                sock.send(DatagramPacket(punch, punch.size, InetAddress.getByName(host), port))
            }
            delay(180L)
        }
    }

    private fun sendToDirectPeers(bytes: ByteArray) {
        for (peer in knownPeers.values) {
            if (peer.directReachable && peer.udpHost.isNotBlank() && peer.udpPort in 1..65535) {
                sendUdpSingle(peer.udpHost, peer.udpPort, bytes)
            }
        }
    }

    private fun sendUdpSingle(host: String, port: Int, bytes: ByteArray) {
        val sock = udpSocket ?: return
        if (sock.isClosed) return
        runCatching {
            sock.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(host), port))
        }
    }

    private fun stopActiveSession() {
        synchronized(lifecycleLock) {
            stopActiveSessionLocked()
        }
    }

    private fun stopActiveSessionLocked() {
        meshJob?.cancel(null)
        meshJob = null
        udpReadJob?.cancel(null)
        udpReadJob = null
        signalingClient?.close()
        signalingClient = null
        runCatching { udpSocket?.close() }
        udpSocket = null
        connectedBrokerLabel = null
        stunMapped = null
        knownPeers.clear()
    }
}
