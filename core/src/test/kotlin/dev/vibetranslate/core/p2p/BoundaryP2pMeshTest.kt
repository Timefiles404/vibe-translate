package dev.vibetranslate.core.p2p

import dev.vibetranslate.core.boundary.BoundaryKey
import dev.vibetranslate.core.boundary.TranslationBoundary
import dev.vibetranslate.core.glossary.BoundaryCrowdsourcedStore
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BoundaryP2pMeshTest {

    @Test
    fun `ed25519 envelope signing verifies authentic packets and rejects tampering or spoofed peerId`() {
        val alice = P2pSigningIdentity.generateEphemeral()
        val topicId = BoundaryP2pTopic.topicIdFor(BoundaryKey.forServer("play.wynncraft.com"))

        val unsigned = P2pEnvelope(
            packetId = P2pEnvelopeCodec.newPacketId(),
            topicId = topicId,
            type = P2pMessageType.HELLO,
            senderPeerId = alice.peerId,
            senderPubKey = alice.publicKeyBase64,
            sentAtMs = 1_700_000_000_000L,
            hello = HelloPayload(entryCount = 5),
        )
        val signed = P2pEnvelopeCodec.signEnvelope(alice, unsigned)
        assertTrue(P2pEnvelopeCodec.verifyEnvelope(signed, topicId))

        // Reject wrong topic
        assertFalse(P2pEnvelopeCodec.verifyEnvelope(signed, "deadbeef0000"))

        // Reject tampered payload
        val tampered = signed.copy(hello = HelloPayload(entryCount = 999))
        assertFalse(P2pEnvelopeCodec.verifyEnvelope(tampered, topicId))

        // Reject spoofed peerId
        val spoofed = signed.copy(senderPeerId = "peer_0000000000000000")
        assertFalse(P2pEnvelopeCodec.verifyEnvelope(spoofed, topicId))
    }

    @Test
    fun `stun client builds RFC 5389 binding request and decodes XOR-MAPPED-ADDRESS IPv4`() {
        val txId = ByteArray(12) { (it + 1).toByte() }
        val (req, returnedTx) = StunClient.buildBindingRequest(txId)
        assertEquals(20, req.size)
        assertEquals(0x00, req[0].toInt() and 0xFF)
        assertEquals(0x01, req[1].toInt() and 0xFF)
        assertTrue(txId.contentEquals(returnedTx))

        // Construct synthetic RFC 5389 Binding Success response for 203.0.113.42:54321
        val expectedPort = 54321
        val xorPort = expectedPort xor 0x2112
        val ip = byteArrayOf(203.toByte(), 0, 113, 42)
        val cookie = byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42)
        val resp = ByteArray(32)
        resp[0] = 0x01
        resp[1] = 0x01 // Binding Success
        resp[2] = 0x00
        resp[3] = 0x0C // attr length = 12 bytes
        System.arraycopy(cookie, 0, resp, 4, 4)
        System.arraycopy(txId, 0, resp, 8, 12)
        // XOR-MAPPED-ADDRESS (0x0020), len 8
        resp[20] = 0x00
        resp[21] = 0x20
        resp[22] = 0x00
        resp[23] = 0x08
        resp[24] = 0x00
        resp[25] = 0x01 // IPv4
        resp[26] = ((xorPort ushr 8) and 0xFF).toByte()
        resp[27] = (xorPort and 0xFF).toByte()
        for (i in 0 until 4) {
            resp[28 + i] = (ip[i].toInt() xor cookie[i].toInt()).toByte()
        }

        val mapped = StunClient.parseBindingResponse(resp, resp.size, txId, "Xiaomi")
        assertNotNull(mapped)
        assertEquals("203.0.113.42", mapped!!.host)
        assertEquals(54321, mapped.port)
        assertEquals("Xiaomi", mapped.stunProvider)
    }

    @Test
    fun `mqtt 311 binary codec encodes and decodes concatenated CONNACK, PUBLISH, and PINGRESP packets`() {
        val connect = Mqtt311Codec.encodeConnect("vt_test123")
        assertEquals(0x10, connect[0].toInt() and 0xFF)

        val sub = Mqtt311Codec.encodeSubscribe(7, "vibetranslate/v1/b/abc123")
        assertEquals(0x82, sub[0].toInt() and 0xFF)

        val payload = """{"term":"Fixate","trans":"凝视"}""".toByteArray(StandardCharsets.UTF_8)
        val pub = Mqtt311Codec.encodePublishQos0("vibetranslate/v1/b/abc123", payload)
        val connAck = byteArrayOf(0x20, 0x02, 0x00, 0x00)
        val pingResp = byteArrayOf(0xD0.toByte(), 0x00)

        val stream = connAck + pub + pingResp
        val (packets, leftover) = Mqtt311Codec.decodeStream(stream)
        assertEquals(0, leftover.size)
        assertEquals(3, packets.size)
        assertEquals(Mqtt311Codec.DecodedPacket.ConnAck(0), packets[0])
        val decodedPub = packets[1] as Mqtt311Codec.DecodedPacket.Publish
        assertEquals("vibetranslate/v1/b/abc123", decodedPub.topic)
        assertTrue(payload.contentEquals(decodedPub.payload))
        assertEquals(Mqtt311Codec.DecodedPacket.PingResp, packets[2])
    }

    @Test
    fun `peer traffic guard deduplicates replays and enforces per-peer rate limit`() {
        val guard = PeerTrafficGuard(maxTermDeltasPerMinute = 3)
        assertTrue(guard.accept("peer_a", "pkt_1", P2pMessageType.TERM_DELTA))
        assertFalse(guard.accept("peer_a", "pkt_1", P2pMessageType.TERM_DELTA)) // duplicate rejected
        assertTrue(guard.accept("peer_a", "pkt_2", P2pMessageType.TERM_DELTA))
        assertTrue(guard.accept("peer_a", "pkt_3", P2pMessageType.TERM_DELTA))
        assertFalse(guard.accept("peer_a", "pkt_4", P2pMessageType.TERM_DELTA)) // rate limited
        assertTrue(guard.accept("peer_b", "pkt_5", P2pMessageType.TERM_DELTA)) // different peer allowed
    }

    @Test
    fun `two peers sync signed glossary annotation end-to-end over real localhost UDP`() {
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val serverKey = BoundaryKey.forServer("mc.caketower.test")
        val aliceId = P2pSigningIdentity.generateEphemeral()
        val bobId = P2pSigningIdentity.generateEphemeral()

        val aliceBoundary = TranslationBoundary(
            key = serverKey,
            crowdsourced = BoundaryCrowdsourcedStore(localPeerId = aliceId.peerId),
        )
        val bobBoundary = TranslationBoundary(
            key = serverKey,
            crowdsourced = BoundaryCrowdsourcedStore(localPeerId = bobId.peerId),
        )

        val mergedLatch = CountDownLatch(1)
        var mergedTerm: String? = null

        val meshAlice = BoundaryP2pMeshService(scopeA, aliceId)
        val meshBob = BoundaryP2pMeshService(
            scope = scopeB,
            identity = bobId,
            onRemoteTermMerged = { _, term ->
                mergedTerm = term
                mergedLatch.countDown()
            },
        )

        try {
            meshAlice.startLocalUdpSocketForBoundary(aliceBoundary)
            val bobPort = meshBob.startLocalUdpSocketForBoundary(bobBoundary)

            // Alice annotates "Meteor Shower" -> "流星雨" and sends signed UDP delta to Bob
            assertNotNull(aliceBoundary.crowdsourced.submitAnnotation("Meteor Shower", "流星雨", "zh-CN"))
            val entry = aliceBoundary.crowdsourced.snapshot().entries.first()
            assertTrue(meshAlice.sendSignedTermDirectUdp("127.0.0.1", bobPort, entry))

            assertTrue(mergedLatch.await(3, TimeUnit.SECONDS), "Bob should receive & merge Alice's signed UDP delta")
            assertEquals("Meteor Shower", mergedTerm)

            val bobResolved = bobBoundary.crowdsourced.resolveTerm("Meteor Shower", "zh-CN")
            assertNotNull(bobResolved)
            assertEquals("流星雨", bobResolved!!.winning.candidate.text)
            assertEquals(1, meshBob.statusSnapshot().directUdpPeerCount)
        } finally {
            meshAlice.shutdown()
            meshBob.shutdown()
            scopeA.cancel()
            scopeB.cancel()
        }
    }
}
