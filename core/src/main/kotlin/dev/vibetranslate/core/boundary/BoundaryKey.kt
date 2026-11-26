package dev.vibetranslate.core.boundary

import java.security.MessageDigest
import kotlinx.serialization.Serializable

/**
 * Deterministic isolation identifier for servers, modpacks, and singleplayer worlds.
 */
@Serializable
data class BoundaryKey(
    val kind: Kind,
    val hash16: String,
) {
    @Serializable
    enum class Kind(val prefix: String) {
        SERVER("server"),
        PACK("pack"),
        WORLD("world"),
    }

    val id: String get() = "${kind.prefix}:$hash16"
    val isStaticPack: Boolean get() = kind == Kind.PACK

    fun toDirectoryName(): String = "${kind.prefix}_$hash16"

    override fun toString(): String = id

    companion object {
        private const val DEFAULT_MC_PORT = 25565

        fun forServer(rawAddress: String): BoundaryKey {
            val normalized = normalizeServerAddress(rawAddress)
            return BoundaryKey(Kind.SERVER, sha256Hex16(normalized))
        }

        fun forModpack(modIdVersions: Collection<String>): BoundaryKey {
            val canonical = modIdVersions
                .asSequence()
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
                .joinToString("\n")
            return BoundaryKey(Kind.PACK, sha256Hex16(canonical.ifEmpty { "vanilla" }))
        }

        fun forSingleplayerWorld(worldFolderOrSeed: String): BoundaryKey {
            val canonical = worldFolderOrSeed.trim()
            return BoundaryKey(Kind.WORLD, sha256Hex16(canonical.ifEmpty { "default_world" }))
        }

        internal fun normalizeServerAddress(raw: String): String {
            val trimmed = raw.trim().lowercase()
            if (trimmed.isEmpty()) return "localhost:$DEFAULT_MC_PORT"

            // Handle bracketed IPv6: [2001:db8::1]:25565 or [2001:db8::1]
            if (trimmed.startsWith("[")) {
                val closeIdx = trimmed.indexOf(']')
                if (closeIdx > 0) {
                    val host = trimmed.substring(0, closeIdx + 1)
                    val rest = trimmed.substring(closeIdx + 1)
                    val port = if (rest.startsWith(":") && rest.length > 1) {
                        rest.substring(1).toIntOrNull() ?: DEFAULT_MC_PORT
                    } else {
                        DEFAULT_MC_PORT
                    }
                    return "$host:$port"
                }
            }

            val colonIdx = trimmed.lastIndexOf(':')
            val hasPort = colonIdx > 0 && trimmed.indexOf(':') == colonIdx
            val rawHost = if (hasPort) trimmed.substring(0, colonIdx) else trimmed
            val cleanHost = rawHost.trimEnd('.')
            val port = if (hasPort) {
                trimmed.substring(colonIdx + 1).toIntOrNull() ?: DEFAULT_MC_PORT
            } else {
                DEFAULT_MC_PORT
            }
            return "$cleanHost:$port"
        }

        internal fun sha256Hex16(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(16)
            for (i in 0 until 8) {
                sb.append(String.format("%02x", digest[i].toInt() and 0xFF))
            }
            return sb.toString()
        }
    }
}
