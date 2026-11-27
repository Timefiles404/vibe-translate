package dev.vibetranslate.core.p2p

import dev.vibetranslate.core.boundary.BoundaryKey
import dev.vibetranslate.core.glossary.TermEntry
import dev.vibetranslate.core.model.BoundaryArchetype
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Deterministic opaque P2P topic derived from [BoundaryKey].
 * Public brokers see only a 24-hex one-way SHA-256 hash and cannot recover server hostnames.
 */
object BoundaryP2pTopic {
    const val PROTOCOL_VERSION = 1

    fun topicIdFor(boundaryKey: BoundaryKey): String {
        val raw = "vibe-translate:p2p:v$PROTOCOL_VERSION:${boundaryKey.id}"
        val hash = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(StandardCharsets.UTF_8))
        return hash.take(12).joinToString("") { "%02x".format(it) }
    }

    fun mqttTopicFor(boundaryKey: BoundaryKey): String = "vibetranslate/v1/b/${topicIdFor(boundaryKey)}"

    /**
     * By default, only multiplayer `server:` boundaries join the optional public P2P glossary mesh.
     * Private singleplayer `world:` saves remain 100% local.
     */
    fun isEligibleByDefault(boundaryKey: BoundaryKey): Boolean = boundaryKey.id.startsWith("server:")
}

/**
 * Anonymous local Ed25519 signing identity stored strictly in `<configRoot>/p2p/identity.json`.
 * Guarantees peers cannot forge each other's `peerId` to stuff votes or impersonate others.
 */
class P2pSigningIdentity private constructor(
    val peerId: String,
    val publicKeyBase64: String,
    private val privateKey: PrivateKey?,
) {
    fun sign(payload: ByteArray): String {
        val priv = privateKey ?: return ""
        val sig = Signature.getInstance("Ed25519")
        sig.initSign(priv)
        sig.update(payload)
        return Base64.getEncoder().encodeToString(sig.sign())
    }

    companion object {
        @Serializable
        private data class StoredKeyPair(
            val peerId: String,
            val publicKeyBase64: String,
            val privateKeyBase64: String = "",
            val createdAtMs: Long = 0L,
        )

        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

        fun loadOrCreate(configRoot: Path?): P2pSigningIdentity {
            if (configRoot == null) return generateEphemeral()
            val p2pDir = configRoot.resolve("p2p")
            val idFile = p2pDir.resolve("identity.json")
            runCatching {
                if (Files.exists(idFile)) {
                    val parsed = json.decodeFromString<StoredKeyPair>(Files.readString(idFile, StandardCharsets.UTF_8))
                    if (parsed.publicKeyBase64.isNotBlank() && parsed.privateKeyBase64.isNotBlank()) {
                        val kf = KeyFactory.getInstance("Ed25519")
                        val priv = kf.generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(parsed.privateKeyBase64)))
                        val derivedId = derivePeerId(Base64.getDecoder().decode(parsed.publicKeyBase64))
                        return P2pSigningIdentity(derivedId, parsed.publicKeyBase64, priv)
                    }
                }
            }

            val fresh = generateEphemeral()
            val privBytes = fresh.privateKey?.encoded
            if (privBytes != null) {
                runCatching {
                    Files.createDirectories(p2pDir)
                    val tmp = p2pDir.resolve("identity.json.tmp")
                    val stored = StoredKeyPair(
                        peerId = fresh.peerId,
                        publicKeyBase64 = fresh.publicKeyBase64,
                        privateKeyBase64 = Base64.getEncoder().encodeToString(privBytes),
                        createdAtMs = System.currentTimeMillis(),
                    )
                    Files.writeString(tmp, json.encodeToString(stored), StandardCharsets.UTF_8)
                    Files.move(tmp, idFile, StandardCopyOption.REPLACE_EXISTING)
                }
            }
            return fresh
        }

        fun generateEphemeral(): P2pSigningIdentity {
            return runCatching {
                val kpg = KeyPairGenerator.getInstance("Ed25519")
                val kp = kpg.generateKeyPair()
                val pubBytes = kp.public.encoded
                val peerId = derivePeerId(pubBytes)
                P2pSigningIdentity(peerId, Base64.getEncoder().encodeToString(pubBytes), kp.private)
            }.getOrElse {
                val rnd = ByteArray(16).also { SecureRandom().nextBytes(it) }
                val peerId = derivePeerId(rnd)
                P2pSigningIdentity(peerId, Base64.getEncoder().encodeToString(rnd), null)
            }
        }

        fun derivePeerId(publicKeyEncoded: ByteArray): String {
            val hash = MessageDigest.getInstance("SHA-256").digest(publicKeyEncoded)
            return "peer_" + hash.take(8).joinToString("") { "%02x".format(it) }
        }

        fun verify(peerId: String, publicKeyBase64: String, payload: ByteArray, signatureBase64: String): Boolean {
            if (publicKeyBase64.isBlank() || signatureBase64.isBlank()) return false
            return runCatching {
                val pubBytes = Base64.getDecoder().decode(publicKeyBase64)
                if (derivePeerId(pubBytes) != peerId) return false
                val kf = KeyFactory.getInstance("Ed25519")
                val pubKey: PublicKey = kf.generatePublic(X509EncodedKeySpec(pubBytes))
                val sig = Signature.getInstance("Ed25519")
                sig.initVerify(pubKey)
                sig.update(payload)
                sig.verify(Base64.getDecoder().decode(signatureBase64))
            }.getOrDefault(false)
        }
    }
}

@Serializable
enum class P2pMessageType {
    HELLO,
    SYNC_DIGEST,
    TERM_DELTA,
    LORE_FACT,
}

@Serializable
data class HelloPayload(
    val udpHost: String = "",
    val udpPort: Int = 0,
    val entryCount: Int = 0,
    val dominantLanguage: String = "",
    val archetype: String = BoundaryArchetype.VANILLA_SURVIVAL.name,
)

@Serializable
data class SyncDigestPayload(
    val termTimestamps: Map<String, Long> = emptyMap(),
)

@Serializable
data class LoreFactPayload(
    val archetype: String = "",
    val summary: String = "",
)

@Serializable
data class P2pEnvelope(
    val v: Int = BoundaryP2pTopic.PROTOCOL_VERSION,
    val packetId: String,
    val topicId: String,
    val type: P2pMessageType,
    val senderPeerId: String,
    val senderPubKey: String,
    val sentAtMs: Long,
    val hello: HelloPayload? = null,
    val digest: SyncDigestPayload? = null,
    val termDelta: TermEntry? = null,
    val loreFact: LoreFactPayload? = null,
    val signature: String = "",
)

object P2pEnvelopeCodec {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val random = SecureRandom()

    fun signEnvelope(identity: P2pSigningIdentity, unsigned: P2pEnvelope): P2pEnvelope {
        val canonical = canonicalSigningBytes(unsigned.copy(signature = ""))
        val sig = identity.sign(canonical)
        return unsigned.copy(signature = sig)
    }

    fun verifyEnvelope(envelope: P2pEnvelope, expectedTopicId: String): Boolean {
        if (envelope.v != BoundaryP2pTopic.PROTOCOL_VERSION) return false
        if (envelope.topicId != expectedTopicId) return false
        if (envelope.packetId.length !in 6..40) return false
        val canonical = canonicalSigningBytes(envelope.copy(signature = ""))
        return P2pSigningIdentity.verify(
            peerId = envelope.senderPeerId,
            publicKeyBase64 = envelope.senderPubKey,
            payload = canonical,
            signatureBase64 = envelope.signature,
        )
    }

    fun encode(envelope: P2pEnvelope): ByteArray =
        json.encodeToString(envelope).toByteArray(StandardCharsets.UTF_8)

    fun decode(bytes: ByteArray): P2pEnvelope? = runCatching {
        if (bytes.size > 4096) return null
        json.decodeFromString<P2pEnvelope>(String(bytes, StandardCharsets.UTF_8))
    }.getOrNull()

    fun newPacketId(): String {
        val bytes = ByteArray(6)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun canonicalSigningBytes(unsigned: P2pEnvelope): ByteArray =
        json.encodeToString(unsigned).toByteArray(StandardCharsets.UTF_8)
}

/**
 * Per-peer sliding-window rate limiter & packet-ID deduplicator protecting against P2P spam/loops.
 */
class PeerTrafficGuard(
    private val maxTermDeltasPerMinute: Int = 15,
    private val maxControlPerMinute: Int = 12,
    private val maxSeenPackets: Int = 1024,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    private val seenLock = Any()
    private val seenPackets = object : LinkedHashMap<String, Long>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean {
            return size > maxSeenPackets
        }
    }

    private val peerWindows = ConcurrentHashMap<String, ArrayDeque<Long>>()

    fun accept(peerId: String, packetId: String, type: P2pMessageType): Boolean {
        val now = clockMillis()
        synchronized(seenLock) {
            if (seenPackets.containsKey(packetId)) return false
            seenPackets[packetId] = now
        }

        val bucketKey = "$peerId:${if (type == P2pMessageType.TERM_DELTA) "term" else "ctrl"}"
        val limit = if (type == P2pMessageType.TERM_DELTA) maxTermDeltasPerMinute else maxControlPerMinute
        val deque = peerWindows.computeIfAbsent(bucketKey) { ArrayDeque() }
        synchronized(deque) {
            val cutoff = now - 60_000L
            while (deque.isNotEmpty() && deque.first() < cutoff) {
                deque.removeFirst()
            }
            if (deque.size >= limit) return false
            deque.addLast(now)
            return true
        }
    }
}
