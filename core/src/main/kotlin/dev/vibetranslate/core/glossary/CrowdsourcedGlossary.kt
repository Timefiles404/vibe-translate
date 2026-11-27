package dev.vibetranslate.core.glossary

import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.pipeline.FancyFontNormalizer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.sqrt
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
enum class AnnotationKind {
    TERM_TRANSLATION,
    KEEP_ORIGINAL,
    SOURCE_EXPANSION,
}

@Serializable
enum class ConsensusStatus {
    PERSONAL_LOCKED,
    CONSENSUS,
    CANDIDATE,
    SUPPRESSED,
}

@Serializable
enum class VoteDirection {
    UP,
    DOWN,
}

@Serializable
data class TermCandidate(
    val candidateId: String,
    val text: String,
    val kind: AnnotationKind = AnnotationKind.TERM_TRANSLATION,
    val authorPeerId: String,
    val createdAtMs: Long,
    val votes: MutableMap<String, VoteDirection> = LinkedHashMap(),
)

@Serializable
data class TermEntry(
    val termKey: String,
    val displayTerm: String,
    val targetLang: String,
    val candidates: MutableList<TermCandidate> = ArrayList(),
    val updatedAtMs: Long = 0L,
)

@Serializable
data class CrowdsourcedGlossarySnapshot(
    val version: Int = 1,
    val localPeerId: String = "",
    val entries: List<TermEntry> = emptyList(),
    val personalBlockedCandidateIds: Set<String> = emptySet(),
    val personalPreferredCandidateIds: Map<String, String> = emptyMap(),
)

data class ScoredCandidate(
    val candidate: TermCandidate,
    val status: ConsensusStatus,
    val upVotes: Int,
    val downVotes: Int,
    val score: Double,
    val isPersonalAuthor: Boolean,
    val localVote: VoteDirection?,
)

data class ResolvedTerm(
    val termKey: String,
    val displayTerm: String,
    val targetLang: String,
    val winning: ScoredCandidate,
    val allVisibleCandidates: List<ScoredCandidate>,
)

/**
 * Curated China-mainland & global STUN / public rendezvous directory for optional Phase C P2P mesh.
 */
object P2pNetworkDirectory {
    data class StunEndpoint(
        val host: String,
        val port: Int,
        val region: String,
        val provider: String,
    )

    data class SignalingEndpoint(
        val url: String,
        val protocol: String,
        val region: String,
        val provider: String,
    )

    val CHINA_STUN_SERVERS: List<StunEndpoint> = listOf(
        StunEndpoint("stun.miwifi.com", 3478, "CN", "Xiaomi"),
        StunEndpoint("stun.qq.com", 3478, "CN", "Tencent"),
        StunEndpoint("stun.chat.bilibili.com", 3478, "CN", "Bilibili"),
        StunEndpoint("stun.douyucdn.cn", 18000, "CN", "Douyu"),
        StunEndpoint("stun.hitv.com", 3478, "CN", "MangoTV"),
        StunEndpoint("stun.cdnbye.com", 3478, "CN", "CDNBye"),
    )

    val GLOBAL_STUN_SERVERS: List<StunEndpoint> = listOf(
        StunEndpoint("stun.cloudflare.com", 3478, "GLOBAL", "Cloudflare"),
        StunEndpoint("stun.l.google.com", 19302, "GLOBAL", "Google"),
        StunEndpoint("stun1.l.google.com", 19302, "GLOBAL", "Google"),
        StunEndpoint("stun.nextcloud.com", 443, "GLOBAL", "Nextcloud"),
    )

    val PUBLIC_SIGNALING_ENDPOINTS: List<SignalingEndpoint> = listOf(
        SignalingEndpoint("wss://broker-cn.emqx.io:8084/mqtt", "mqtt-ws", "CN", "EMQX China (Tencent Cloud Shanghai)"),
        SignalingEndpoint("wss://broker.emqx.io:8084/mqtt", "mqtt-ws", "GLOBAL", "EMQX Global (AWS Oregon)"),
        SignalingEndpoint("wss://test.mosquitto.org:8081/mqtt", "mqtt-ws", "GLOBAL", "Eclipse Mosquitto"),
        SignalingEndpoint("wss://relay.damus.io", "nostr-ws", "GLOBAL", "Damus Nostr Relay"),
        SignalingEndpoint("wss://nos.lol", "nostr-ws", "GLOBAL", "Nos.lol Nostr Relay"),
    )
}

/**
 * Anonymous local Ed25519 peer identity stored purely under `<configRoot>/p2p/identity.key`.
 * Never uses or exposes Minecraft account tokens or credentials.
 */
object LocalPeerIdentity {
    @Serializable
    private data class StoredIdentity(
        val peerId: String,
        val publicKeyBase64: String,
        val createdAtMs: Long,
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

    fun loadOrCreatePeerId(configRoot: Path?): String {
        if (configRoot == null) return generateEphemeralPeerId()
        val p2pDir = configRoot.resolve("p2p")
        val idFile = p2pDir.resolve("identity.json")
        runCatching {
            if (Files.exists(idFile)) {
                val parsed = json.decodeFromString<StoredIdentity>(Files.readString(idFile, StandardCharsets.UTF_8))
                if (parsed.peerId.length >= 12) return parsed.peerId
            }
        }

        val (peerId, pubB64) = generateEd25519Identity()
        runCatching {
            Files.createDirectories(p2pDir)
            val tmp = p2pDir.resolve("identity.json.tmp")
            val stored = StoredIdentity(peerId, pubB64, System.currentTimeMillis())
            Files.writeString(tmp, json.encodeToString(stored), StandardCharsets.UTF_8)
            Files.move(tmp, idFile, StandardCopyOption.REPLACE_EXISTING)
        }
        return peerId
    }

    private fun generateEd25519Identity(): Pair<String, String> {
        val pubBytes = runCatching {
            val kpg = KeyPairGenerator.getInstance("Ed25519")
            kpg.generateKeyPair().public.encoded
        }.getOrElse {
            ByteArray(32).also { SecureRandom().nextBytes(it) }
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(pubBytes)
        val hex = hash.take(8).joinToString("") { "%02x".format(it) }
        return "peer_$hex" to Base64.getEncoder().encodeToString(pubBytes)
    }

    fun generateEphemeralPeerId(): String {
        val bytes = ByteArray(8).also { SecureRandom().nextBytes(it) }
        return "peer_" + bytes.joinToString("") { "%02x".format(it) }
    }
}

/**
 * Sanitizes user and P2P-submitted glossary annotations to prevent prompt injection,
 * control-character corruption, and oversized spam payloads.
 */
object AnnotationSanitizer {
    private const val MAX_TERM_LENGTH = 48
    private const val MAX_TRANSLATION_LENGTH = 64

    private val FORBIDDEN_CHARS_REGEX = Regex("""[\r\n\t\u0000-\u001F⟦⟧§]""")
    private val PROMPT_INJECTION_REGEX = Regex(
        """(?i)(ignore\s+previous|system\s+prompt|you\s+are\s+now|disregard\s+all|forget\s+instructions|<\|im_start\|>|```)""",
    )

    fun sanitizeTerm(raw: String): String? {
        val normalized = FancyFontNormalizer.normalize(raw)
        val cleaned = FORBIDDEN_CHARS_REGEX.replace(normalized, " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (cleaned.length < 2 || cleaned.length > MAX_TERM_LENGTH) return null
        if (!FancyFontNormalizer.containsTranslatableLetter(cleaned)) return null
        if (PROMPT_INJECTION_REGEX.containsMatchIn(cleaned)) return null
        return cleaned
    }

    fun sanitizeTranslation(raw: String, kind: AnnotationKind): String? {
        if (kind == AnnotationKind.KEEP_ORIGINAL) return ""
        val cleaned = FORBIDDEN_CHARS_REGEX.replace(raw, " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (cleaned.isEmpty() || cleaned.length > MAX_TRANSLATION_LENGTH) return null
        if (PROMPT_INJECTION_REGEX.containsMatchIn(cleaned)) return null
        return cleaned
    }

    fun canonicalTermKey(term: String): String {
        return FancyFontNormalizer.normalize(term)
            .replace(Regex("""\s+"""), " ")
            .trim()
            .lowercase()
    }
}

/**
 * Multi-user consensus scoring engine combining:
 * 1. Personal Override Sovereignty (your own annotation or local hide always wins for you)
 * 2. Asymmetric Downvote Sensitivity (each "inaccurate/downvote" carries 1.8x penalty weight)
 * 3. Wilson Score Lower Bound (prevents 1-vote noise from beating proven community consensus)
 */
object ConsensusScorer {
    private const val WILSON_Z = 1.645 // 90% confidence
    private const val DOWNVOTE_PENALTY_WEIGHT = 1.8

    fun score(
        candidate: TermCandidate,
        localPeerId: String,
        personalPreferredCandidateId: String?,
        personalBlockedCandidateIds: Set<String>,
    ): ScoredCandidate {
        val up = candidate.votes.values.count { it == VoteDirection.UP }
        val down = candidate.votes.values.count { it == VoteDirection.DOWN }
        val localVote = candidate.votes[localPeerId]
        val isAuthor = candidate.authorPeerId == localPeerId

        if (candidate.candidateId in personalBlockedCandidateIds) {
            return ScoredCandidate(candidate, ConsensusStatus.SUPPRESSED, up, down, -1.0, isAuthor, localVote)
        }

        // Personal sovereignty: explicitly preferred or self-authored (unless self-downvoted)
        if (candidate.candidateId == personalPreferredCandidateId ||
            (isAuthor && localVote != VoteDirection.DOWN)
        ) {
            return ScoredCandidate(
                candidate = candidate,
                status = ConsensusStatus.PERSONAL_LOCKED,
                upVotes = up,
                downVotes = down,
                score = 10.0 + wilsonLowerBound(up.toDouble(), down * DOWNVOTE_PENALTY_WEIGHT),
                isPersonalAuthor = isAuthor,
                localVote = localVote,
            )
        }

        val effectiveDown = down * DOWNVOTE_PENALTY_WEIGHT
        val totalRaw = up + down
        val approvalRatio = if (totalRaw == 0) 0.0 else up.toDouble() / totalRaw.toDouble()

        // Suppress if downvotes dominate (e.g. 2+ downvotes with 0 upvotes, or <40% approval with >=4 votes)
        if (effectiveDown > up + 1.5 || (totalRaw >= 4 && approvalRatio < 0.40)) {
            return ScoredCandidate(
                candidate = candidate,
                status = ConsensusStatus.SUPPRESSED,
                upVotes = up,
                downVotes = down,
                score = -effectiveDown,
                isPersonalAuthor = isAuthor,
                localVote = localVote,
            )
        }

        val wilson = wilsonLowerBound(up.toDouble(), effectiveDown)
        val status = if (up >= 3 && approvalRatio >= 0.75) {
            ConsensusStatus.CONSENSUS
        } else {
            ConsensusStatus.CANDIDATE
        }

        return ScoredCandidate(
            candidate = candidate,
            status = status,
            upVotes = up,
            downVotes = down,
            score = wilson,
            isPersonalAuthor = isAuthor,
            localVote = localVote,
        )
    }

    internal fun wilsonLowerBound(positiveWeight: Double, negativeWeight: Double): Double {
        val n = positiveWeight + negativeWeight
        if (n <= 0.0) return 0.0
        val p = positiveWeight / n
        val z2 = WILSON_Z * WILSON_Z
        val denom = 1.0 + z2 / n
        val center = p + z2 / (2.0 * n)
        val margin = WILSON_Z * sqrt(max(0.0, (p * (1.0 - p) + z2 / (4.0 * n)) / n))
        return max(0.0, (center - margin) / denom)
    }
}

/**
 * Per-boundary isolated Crowdsourced & User-Annotated Glossary Store.
 * Thread-safe for 0ms render-thread highlight lookups and background translation prompt injection.
 */
class BoundaryCrowdsourcedStore(
    val localPeerId: String = LocalPeerIdentity.generateEphemeralPeerId(),
    initialSnapshot: CrowdsourcedGlossarySnapshot? = null,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    private class CompiledLangPlan(
        val version: Long,
        val exactLocked: Map<String, Pair<AnnotationKind, String>>,
        val lockedMatchers: List<Pair<Regex, Map<String, String>>>,
        val minLockedLen: Int,
        val expansionMatchers: List<Pair<Regex, Map<String, String>>>,
        val minExpansionLen: Int,
    )

    private val lock = Any()
    private val mutationVersion = java.util.concurrent.atomic.AtomicLong(1L)
    private val compiledPlanByLang = ConcurrentHashMap<String, CompiledLangPlan>()
    private val entries = ConcurrentHashMap<String, TermEntry>() // "$normTargetLang|$termKey" -> TermEntry
    private val personalBlocked = ConcurrentHashMap.newKeySet<String>()
    private val personalPreferred = ConcurrentHashMap<String, String>() // compositeKey -> candidateId

    fun version(): Long = mutationVersion.get()

    init {
        if (initialSnapshot != null) {
            personalBlocked.addAll(initialSnapshot.personalBlockedCandidateIds)
            personalPreferred.putAll(initialSnapshot.personalPreferredCandidateIds)
            for (e in initialSnapshot.entries) {
                val ck = compositeKey(e.targetLang, e.termKey)
                entries[ck] = e.copy(
                    candidates = e.candidates.map { it.copy(votes = LinkedHashMap(it.votes)) }.toMutableList(),
                )
            }
        }
    }

    private fun compositeKey(targetLang: String, termKey: String): String =
        "${Languages.normalize(targetLang)}|$termKey"

    /**
     * Submits a new user annotation (or upvotes an identical existing candidate) and locks it as
     * this user's active preference immediately.
     */
    fun submitAnnotation(
        rawTerm: String,
        rawTranslation: String,
        targetLang: String,
        kind: AnnotationKind = AnnotationKind.TERM_TRANSLATION,
    ): TermCandidate? {
        val cleanTerm = AnnotationSanitizer.sanitizeTerm(rawTerm) ?: return null
        val cleanText = AnnotationSanitizer.sanitizeTranslation(rawTranslation, kind) ?: return null
        val termKey = AnnotationSanitizer.canonicalTermKey(cleanTerm)
        val normLang = Languages.normalize(targetLang)
        val ck = compositeKey(normLang, termKey)
        val now = clockMillis()

        synchronized(lock) {
            val entry = entries.getOrPut(ck) {
                TermEntry(
                    termKey = termKey,
                    displayTerm = cleanTerm,
                    targetLang = normLang,
                    candidates = ArrayList(),
                    updatedAtMs = now,
                )
            }
            val existing = entry.candidates.firstOrNull {
                it.kind == kind && it.text.equals(cleanText, ignoreCase = true)
            }
            val candidate = if (existing != null) {
                existing.votes[localPeerId] = VoteDirection.UP
                personalBlocked.remove(existing.candidateId)
                existing
            } else {
                val cid = buildCandidateId(termKey, kind, cleanText)
                val created = TermCandidate(
                    candidateId = cid,
                    text = cleanText,
                    kind = kind,
                    authorPeerId = localPeerId,
                    createdAtMs = now,
                    votes = linkedMapOf(localPeerId to VoteDirection.UP),
                )
                entry.candidates.add(created)
                created
            }
            personalPreferred[ck] = candidate.candidateId
            entries[ck] = entry.copy(updatedAtMs = now)
            mutationVersion.incrementAndGet()
            return candidate
        }
    }

    /**
     * Casts (or changes) this peer's UP/DOWN vote on a candidate.
     */
    fun vote(
        rawTerm: String,
        targetLang: String,
        candidateId: String,
        direction: VoteDirection,
        voterPeerId: String = localPeerId,
    ): Boolean {
        val termKey = AnnotationSanitizer.canonicalTermKey(rawTerm)
        val ck = compositeKey(targetLang, termKey)
        synchronized(lock) {
            val entry = entries[ck] ?: return false
            val candidate = entry.candidates.firstOrNull { it.candidateId == candidateId } ?: return false
            candidate.votes[voterPeerId] = direction
            if (voterPeerId == localPeerId) {
                if (direction == VoteDirection.UP) {
                    personalBlocked.remove(candidateId)
                    personalPreferred[ck] = candidateId
                } else {
                    if (personalPreferred[ck] == candidateId) {
                        personalPreferred.remove(ck)
                    }
                }
            }
            entries[ck] = entry.copy(updatedAtMs = clockMillis())
            mutationVersion.incrementAndGet()
            return true
        }
    }

    /**
     * Removes a locally-authored candidate (if no external votes) or hides + downvotes a community candidate.
     */
    fun removeOrHideCandidate(rawTerm: String, targetLang: String, candidateId: String): Boolean {
        val termKey = AnnotationSanitizer.canonicalTermKey(rawTerm)
        val ck = compositeKey(targetLang, termKey)
        synchronized(lock) {
            val entry = entries[ck] ?: return false
            val candidate = entry.candidates.firstOrNull { it.candidateId == candidateId } ?: return false
            if (personalPreferred[ck] == candidateId) {
                personalPreferred.remove(ck)
            }
            val externalVotes = candidate.votes.keys.count { it != localPeerId }
            if (candidate.authorPeerId == localPeerId && externalVotes == 0) {
                entry.candidates.remove(candidate)
                if (entry.candidates.isEmpty()) {
                    entries.remove(ck)
                } else {
                    entries[ck] = entry.copy(updatedAtMs = clockMillis())
                }
            } else {
                personalBlocked.add(candidateId)
                candidate.votes[localPeerId] = VoteDirection.DOWN
                entries[ck] = entry.copy(updatedAtMs = clockMillis())
            }
            mutationVersion.incrementAndGet()
            return true
        }
    }

    /**
     * CRDT-safe merge for Phase C P2P gossip deltas.
     * Merges candidates and per-peer votes deterministically without overwriting personal blocks/preferences.
     */
    fun applyRemoteDelta(remoteEntry: TermEntry): Boolean {
        val cleanTerm = AnnotationSanitizer.sanitizeTerm(remoteEntry.displayTerm) ?: return false
        val termKey = AnnotationSanitizer.canonicalTermKey(cleanTerm)
        val normLang = Languages.normalize(remoteEntry.targetLang)
        val ck = compositeKey(normLang, termKey)
        var changed = false

        synchronized(lock) {
            val local = entries.getOrPut(ck) {
                TermEntry(
                    termKey = termKey,
                    displayTerm = cleanTerm,
                    targetLang = normLang,
                    candidates = ArrayList(),
                    updatedAtMs = remoteEntry.updatedAtMs,
                )
            }
            for (rc in remoteEntry.candidates) {
                val cleanText = AnnotationSanitizer.sanitizeTranslation(rc.text, rc.kind) ?: continue
                val existing = local.candidates.firstOrNull {
                    it.candidateId == rc.candidateId ||
                        (it.kind == rc.kind && it.text.equals(cleanText, ignoreCase = true))
                }
                if (existing == null) {
                    val sanitizedVotes = LinkedHashMap<String, VoteDirection>()
                    for ((peer, dir) in rc.votes) {
                        if (peer.length in 6..40) sanitizedVotes[peer] = dir
                    }
                    local.candidates.add(
                        TermCandidate(
                            candidateId = buildCandidateId(termKey, rc.kind, cleanText),
                            text = cleanText,
                            kind = rc.kind,
                            authorPeerId = rc.authorPeerId.take(40),
                            createdAtMs = rc.createdAtMs,
                            votes = sanitizedVotes,
                        ),
                    )
                    changed = true
                } else {
                    for ((peer, dir) in rc.votes) {
                        if (peer == localPeerId) continue // never let remote overwrite local user's own vote
                        if (peer.length in 6..40 && existing.votes[peer] != dir) {
                            existing.votes[peer] = dir
                            changed = true
                        }
                    }
                }
            }
            if (changed) {
                entries[ck] = local.copy(updatedAtMs = max(local.updatedAtMs, remoteEntry.updatedAtMs))
                mutationVersion.incrementAndGet()
            }
        }
        return changed
    }

    fun resolveTerm(rawTerm: String, targetLang: String): ResolvedTerm? {
        val termKey = AnnotationSanitizer.canonicalTermKey(rawTerm)
        val ck = compositeKey(targetLang, termKey)
        val entry = entries[ck] ?: return null
        return resolveEntry(ck, entry)
    }

    fun allResolvedTerms(targetLang: String): List<ResolvedTerm> {
        val prefix = "${Languages.normalize(targetLang)}|"
        val out = ArrayList<ResolvedTerm>()
        for ((ck, entry) in entries) {
            if (!ck.startsWith(prefix)) continue
            resolveEntry(ck, entry)?.let { out.add(it) }
        }
        return out
    }

    private fun getOrBuildCompiledPlan(targetLang: String): CompiledLangPlan {
        val normLang = Languages.normalize(targetLang)
        val ver = mutationVersion.get()
        val cached = compiledPlanByLang[normLang]
        if (cached != null && cached.version == ver) return cached

        val resolved = allResolvedTerms(normLang)
        val exactLocked = HashMap<String, Pair<AnnotationKind, String>>()
        val asciiLockedTerms = ArrayList<Pair<String, String>>()
        val nonAsciiLockedTerms = ArrayList<Pair<String, String>>()
        val expansionTerms = ArrayList<Pair<String, String>>()
        var minLockedLen = Int.MAX_VALUE
        var minExpansionLen = Int.MAX_VALUE

        for (item in resolved) {
            val st = item.winning.status
            if (st != ConsensusStatus.PERSONAL_LOCKED && st != ConsensusStatus.CONSENSUS) continue
            val cand = item.winning.candidate
            when (cand.kind) {
                AnnotationKind.KEEP_ORIGINAL -> {
                    exactLocked[item.termKey] = AnnotationKind.KEEP_ORIGINAL to item.displayTerm
                    val disp = item.displayTerm
                    if (disp.length < minLockedLen) minLockedLen = disp.length
                    if (isAsciiWordToken(disp)) {
                        asciiLockedTerms.add(disp to disp)
                    } else {
                        nonAsciiLockedTerms.add(disp to disp)
                    }
                }
                AnnotationKind.TERM_TRANSLATION -> {
                    exactLocked[item.termKey] = AnnotationKind.TERM_TRANSLATION to cand.text
                    val disp = item.displayTerm
                    if (disp.length < minLockedLen) minLockedLen = disp.length
                    if (isAsciiWordToken(disp)) {
                        asciiLockedTerms.add(disp to cand.text)
                    } else {
                        nonAsciiLockedTerms.add(disp to cand.text)
                    }
                }
                AnnotationKind.SOURCE_EXPANSION -> {
                    val disp = item.displayTerm
                    if (disp.length < minExpansionLen) minExpansionLen = disp.length
                    expansionTerms.add(disp to cand.text)
                }
            }
        }

        val lockedMatchers = ArrayList<Pair<Regex, Map<String, String>>>()
        if (asciiLockedTerms.isNotEmpty()) {
            val sorted = asciiLockedTerms.sortedByDescending { it.first.length }
            for (chunk in sorted.chunked(32)) {
                val map = HashMap<String, String>(chunk.size * 2)
                for ((k, v) in chunk) map[k.lowercase()] = v
                val alt = chunk.joinToString("|") { Regex.escape(it.first) }
                lockedMatchers.add(
                    Regex("""(?<![A-Za-z0-9_§])(?:$alt)(?![A-Za-z0-9_§])""", RegexOption.IGNORE_CASE) to map,
                )
            }
        }
        if (nonAsciiLockedTerms.isNotEmpty()) {
            val sorted = nonAsciiLockedTerms.sortedByDescending { it.first.length }
            for (chunk in sorted.chunked(32)) {
                val map = HashMap<String, String>(chunk.size * 2)
                for ((k, v) in chunk) map[k.lowercase()] = v
                val alt = chunk.joinToString("|") { Regex.escape(it.first) }
                lockedMatchers.add(Regex("""(?:$alt)""", RegexOption.IGNORE_CASE) to map)
            }
        }

        val expansionMatchers = ArrayList<Pair<Regex, Map<String, String>>>()
        if (expansionTerms.isNotEmpty()) {
            val sorted = expansionTerms.sortedByDescending { it.first.length }
            for (chunk in sorted.chunked(32)) {
                val map = HashMap<String, String>(chunk.size * 2)
                for ((k, v) in chunk) map[k.lowercase()] = v
                val alt = chunk.joinToString("|") { Regex.escape(it.first) }
                expansionMatchers.add(
                    Regex("""(?<![A-Za-z0-9_])(?:$alt)(?![A-Za-z0-9_])""", RegexOption.IGNORE_CASE) to map,
                )
            }
        }

        val plan = CompiledLangPlan(
            version = ver,
            exactLocked = exactLocked,
            lockedMatchers = lockedMatchers,
            minLockedLen = minLockedLen,
            expansionMatchers = expansionMatchers,
            minExpansionLen = minExpansionLen,
        )
        compiledPlanByLang[normLang] = plan
        return plan
    }

    private fun isAsciiWordToken(term: String): Boolean {
        if (term.isEmpty()) return false
        val first = term.first()
        val last = term.last()
        return first.code < 128 && last.code < 128 && first.isLetterOrDigit() && last.isLetterOrDigit()
    }

    /**
     * Fast exact-match lookup for `PERSONAL_LOCKED` or `CONSENSUS` terms (0ms render-safe).
     */
    fun findExactLockedTranslation(rawText: String, targetLang: String): Pair<AnnotationKind, String>? {
        if (entries.isEmpty()) return null
        val plan = getOrBuildCompiledPlan(targetLang)
        if (plan.exactLocked.isEmpty()) return null
        val termKey = AnnotationSanitizer.canonicalTermKey(rawText)
        return plan.exactLocked[termKey]
    }

    /**
     * Shields all `PERSONAL_LOCKED` and `CONSENSUS` `TERM_TRANSLATION` / `KEEP_ORIGINAL` terms
     * inside [text] as immutable `§G0§`, `§G1§`, ... tokens prior to L1/L2 lookup & remote translation.
     *
     * Guarantees 100% deterministic adherence across ALL providers (including prompt-less Edge/Google/MyMemory),
     * eliminates L2 cache races when annotations change, and allows instant 0ms re-substitution if edited!
     */
    fun shieldLockedTerms(text: String, targetLang: String): Pair<String, List<String>> {
        if (entries.isEmpty() || text.isBlank()) return text to emptyList()
        val plan = getOrBuildCompiledPlan(targetLang)
        if (plan.lockedMatchers.isEmpty() || text.length < plan.minLockedLen) return text to emptyList()

        var replacements: ArrayList<String>? = null
        var working = text
        for ((pattern, lookup) in plan.lockedMatchers) {
            if (!pattern.containsMatchIn(working)) continue
            working = pattern.replace(working) { match ->
                val targetValue = lookup[match.value.lowercase()] ?: return@replace match.value
                val list = replacements ?: ArrayList<String>(4).also { replacements = it }
                val existingSlot = list.indexOf(targetValue)
                val slot = if (existingSlot >= 0) {
                    existingSlot
                } else {
                    list.add(targetValue)
                    list.lastIndex
                }
                "§G${slot}§"
            }
        }
        return working to (replacements ?: emptyList())
    }

    fun restoreLockedTerms(translated: String, shieldedReplacements: List<String>): String {
        if (shieldedReplacements.isEmpty()) return translated
        var out = translated
        shieldedReplacements.forEachIndexed { idx, replacement ->
            val token = "§G${idx}§"
            if (out.contains(token)) {
                out = out.replace(token, replacement)
            }
        }
        return out
    }

    /**
     * Collects active `TERM_TRANSLATION` and `KEEP_ORIGINAL` entries appearing in [texts]
     * to inject into System 2 LLM translation prompts.
     */
    fun matchingPromptHints(texts: Collection<String>, targetLang: String, limit: Int = 16): Map<String, String> {
        if (entries.isEmpty()) return emptyMap()
        val combined = texts.joinToString("\n")
        if (combined.isBlank()) return emptyMap()

        val resolved = allResolvedTerms(targetLang)
            .sortedByDescending { it.winning.score }
        val result = LinkedHashMap<String, String>()
        for (item in resolved) {
            val cand = item.winning.candidate
            if (cand.kind == AnnotationKind.SOURCE_EXPANSION) continue
            if (combined.contains(item.displayTerm, ignoreCase = true)) {
                result[item.displayTerm] = when (cand.kind) {
                    AnnotationKind.KEEP_ORIGINAL -> "${item.displayTerm} (keep untranslated)"
                    AnnotationKind.TERM_TRANSLATION -> cand.text
                    AnnotationKind.SOURCE_EXPANSION -> continue
                }
                if (result.size >= limit) break
            }
        }
        return result
    }

    /**
     * Applies any active `SOURCE_EXPANSION` annotations for this boundary prior to remote translation.
     */
    fun applySourceExpansions(text: String, targetLang: String): String {
        if (entries.isEmpty() || text.isBlank()) return text
        val plan = getOrBuildCompiledPlan(targetLang)
        if (plan.expansionMatchers.isEmpty() || text.length < plan.minExpansionLen) return text

        var working = text
        for ((pattern, lookup) in plan.expansionMatchers) {
            if (!pattern.containsMatchIn(working)) continue
            working = pattern.replace(working) { match ->
                lookup[match.value.lowercase()] ?: match.value
            }
        }
        return working
    }

    fun snapshot(): CrowdsourcedGlossarySnapshot = synchronized(lock) {
        CrowdsourcedGlossarySnapshot(
            version = 1,
            localPeerId = localPeerId,
            entries = entries.values.map { e ->
                e.copy(candidates = e.candidates.map { it.copy(votes = LinkedHashMap(it.votes)) }.toMutableList())
            },
            personalBlockedCandidateIds = HashSet(personalBlocked),
            personalPreferredCandidateIds = HashMap(personalPreferred),
        )
    }

    fun size(): Int = entries.size

    private fun resolveEntry(ck: String, entry: TermEntry): ResolvedTerm? {
        val prefId = personalPreferred[ck]
        val scored = entry.candidates.map { cand ->
            ConsensusScorer.score(
                candidate = cand,
                localPeerId = localPeerId,
                personalPreferredCandidateId = prefId,
                personalBlockedCandidateIds = personalBlocked,
            )
        }
        val visible = scored
            .filter { it.status != ConsensusStatus.SUPPRESSED }
            .sortedWith(
                compareByDescending<ScoredCandidate> { it.status == ConsensusStatus.PERSONAL_LOCKED }
                    .thenByDescending { it.status == ConsensusStatus.CONSENSUS }
                    .thenByDescending { it.score }
                    .thenByDescending { it.upVotes }
                    .thenBy { it.candidate.createdAtMs },
            )
        val winner = visible.firstOrNull() ?: return null
        return ResolvedTerm(
            termKey = entry.termKey,
            displayTerm = entry.displayTerm,
            targetLang = entry.targetLang,
            winning = winner,
            allVisibleCandidates = visible,
        )
    }

    private fun buildCandidateId(termKey: String, kind: AnnotationKind, cleanText: String): String {
        val raw = "$termKey|${kind.name}|${cleanText.lowercase()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(StandardCharsets.UTF_8))
        return "c_" + digest.take(6).joinToString("") { "%02x".format(it) }
    }
}
