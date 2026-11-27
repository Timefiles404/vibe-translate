package dev.vibetranslate.core.cache

import dev.vibetranslate.core.boundary.BoundaryGlossary
import dev.vibetranslate.core.boundary.BoundaryKey
import dev.vibetranslate.core.boundary.BoundaryProfile
import dev.vibetranslate.core.boundary.GlossarySnapshot
import dev.vibetranslate.core.glossary.CrowdsourcedGlossarySnapshot
import dev.vibetranslate.core.model.Languages
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class TranslationCacheKey(
    val boundaryKey: BoundaryKey,
    val sourceLang: String,
    val targetLang: String,
    val normalizedTemplate: String,
)

/**
 * Thread-safe bounded LRU in-memory cache for sub-0.05ms synchronous render/main-thread reads.
 */
class L1TranslationCache(
    private val maxEntries: Int = 8_192,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    private val lock = Any()
    private val putRev = AtomicLong(0L)
    private val invalidationRev = AtomicLong(0L)
    private val map = object : LinkedHashMap<TranslationCacheKey, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<TranslationCacheKey, String>?): Boolean {
            return size > maxEntries
        }
    }

    fun putRevision(): Long = putRev.get()

    fun invalidationRevision(): Long = invalidationRev.get()

    fun get(key: TranslationCacheKey): String? = synchronized(lock) {
        map[key]
    }

    fun put(key: TranslationCacheKey, translation: String) {
        synchronized(lock) {
            map[key] = translation
        }
        putRev.incrementAndGet()
    }

    fun invalidateBoundary(boundaryKey: BoundaryKey) {
        var removed = false
        synchronized(lock) {
            val iterator = map.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().key.boundaryKey == boundaryKey) {
                    iterator.remove()
                    removed = true
                }
            }
        }
        if (removed) invalidationRev.incrementAndGet()
    }

    fun invalidateMatchingTerm(boundaryKey: BoundaryKey, term: String): Int {
        val needle = term.trim()
        if (needle.isEmpty()) return 0
        var removed = 0
        synchronized(lock) {
            val iterator = map.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.key.boundaryKey == boundaryKey &&
                    entry.key.normalizedTemplate.contains(needle, ignoreCase = true)
                ) {
                    iterator.remove()
                    removed++
                }
            }
        }
        if (removed > 0) invalidationRev.incrementAndGet()
        return removed
    }

    fun size(): Int = synchronized(lock) { map.size }

    fun clear() {
        synchronized(lock) { map.clear() }
        invalidationRev.incrementAndGet()
    }
}

/**
 * Zero-dependency JDK NIO persistent store isolated per [BoundaryKey].
 * Uses baseline `snapshot.ndjson` + append-only `wal.ndjson` with atomic compaction.
 */
class L2BoundaryStore(
    baseConfigDir: Path,
    val boundaryKey: BoundaryKey,
    private val compactThresholdWalLines: Int = 2_000,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    @Serializable
    data class WalRecord(
        val src: String,
        val tgt: String,
        val tpl: String,
        val out: String,
        val ts: Long,
    )

    private data class LocalKey(val src: String, val tgt: String, val tpl: String)

    val directory: Path = baseConfigDir.resolve("boundaries").resolve(boundaryKey.toDirectoryName())
    private val snapshotFile: Path = directory.resolve("snapshot.ndjson")
    private val walFile: Path = directory.resolve("wal.ndjson")
    private val profileFile: Path = directory.resolve("profile.json")
    private val glossaryFile: Path = directory.resolve("glossary.json")
    private val crowdsourcedFile: Path = directory.resolve("crowdsourced_glossary.json")

    private val lineJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val prettyJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

    private val entries = ConcurrentHashMap<LocalKey, WalRecord>()
    private val ioLock = Any()
    private var walAppendsSinceCompact: Int = 0

    @Volatile
    private var loaded: Boolean = false

    fun ensureLoaded() {
        if (loaded) return
        synchronized(ioLock) {
            if (loaded) return
            Files.createDirectories(directory)
            replayNdjsonFile(snapshotFile)
            val walLines = replayNdjsonFile(walFile)
            walAppendsSinceCompact = walLines
            if (walAppendsSinceCompact >= compactThresholdWalLines) {
                compactLocked()
            }
            loaded = true
        }
    }

    fun get(sourceLang: String, targetLang: String, normalizedTemplate: String): String? {
        ensureLoaded()
        val key = LocalKey(Languages.normalize(sourceLang), Languages.normalize(targetLang), normalizedTemplate)
        return entries[key]?.out
    }

    fun put(sourceLang: String, targetLang: String, normalizedTemplate: String, translation: String) {
        ensureLoaded()
        val normSrc = Languages.normalize(sourceLang)
        val normTgt = Languages.normalize(targetLang)
        val record = WalRecord(
            src = normSrc,
            tgt = normTgt,
            tpl = normalizedTemplate,
            out = translation,
            ts = clockMillis(),
        )
        val key = LocalKey(normSrc, normTgt, normalizedTemplate)
        entries[key] = record

        synchronized(ioLock) {
            Files.createDirectories(directory)
            val line = lineJson.encodeToString(record) + "\n"
            Files.writeString(
                walFile,
                line,
                Charsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND,
            )
            walAppendsSinceCompact++
            if (walAppendsSinceCompact >= compactThresholdWalLines) {
                compactLocked()
            }
        }
    }

    fun compact() {
        ensureLoaded()
        synchronized(ioLock) {
            compactLocked()
        }
    }

    fun saveProfile(profile: BoundaryProfile) {
        synchronized(ioLock) {
            Files.createDirectories(directory)
            atomicWriteText(profileFile, prettyJson.encodeToString(profile))
        }
    }

    fun loadProfile(): BoundaryProfile? {
        synchronized(ioLock) {
            if (!Files.exists(profileFile)) return null
            return runCatching {
                prettyJson.decodeFromString<BoundaryProfile>(Files.readString(profileFile, Charsets.UTF_8))
            }.getOrNull()
        }
    }

    fun saveGlossary(glossary: BoundaryGlossary) {
        synchronized(ioLock) {
            Files.createDirectories(directory)
            atomicWriteText(glossaryFile, prettyJson.encodeToString(glossary.snapshot()))
        }
    }

    fun loadGlossary(): BoundaryGlossary {
        synchronized(ioLock) {
            if (!Files.exists(glossaryFile)) return BoundaryGlossary()
            val snap = runCatching {
                prettyJson.decodeFromString<GlossarySnapshot>(Files.readString(glossaryFile, Charsets.UTF_8))
            }.getOrDefault(GlossarySnapshot())
            return BoundaryGlossary(snap)
        }
    }

    fun saveCrowdsourcedGlossary(snapshot: CrowdsourcedGlossarySnapshot) {
        synchronized(ioLock) {
            Files.createDirectories(directory)
            atomicWriteText(crowdsourcedFile, prettyJson.encodeToString(snapshot))
        }
    }

    fun loadCrowdsourcedGlossary(): CrowdsourcedGlossarySnapshot? {
        synchronized(ioLock) {
            if (!Files.exists(crowdsourcedFile)) return null
            return runCatching {
                prettyJson.decodeFromString<CrowdsourcedGlossarySnapshot>(
                    Files.readString(crowdsourcedFile, Charsets.UTF_8),
                )
            }.getOrNull()
        }
    }

    /**
     * Removes any cached L2 translations whose template mentions [term] so updated user/community
     * annotations immediately trigger fresh re-translation on next view.
     */
    fun invalidateMatchingTerm(term: String): Int {
        ensureLoaded()
        val needle = term.trim()
        if (needle.isEmpty()) return 0
        var removed = 0
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.key.tpl.contains(needle, ignoreCase = true)) {
                it.remove()
                removed++
            }
        }
        if (removed > 0) {
            synchronized(ioLock) {
                compactLocked()
            }
        }
        return removed
    }

    fun entryCount(): Int {
        ensureLoaded()
        return entries.size
    }

    private fun replayNdjsonFile(file: Path): Int {
        if (!Files.exists(file)) return 0
        var count = 0
        Files.newBufferedReader(file, Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                count++
                runCatching {
                    val rec = lineJson.decodeFromString<WalRecord>(trimmed)
                    entries[LocalKey(rec.src, rec.tgt, rec.tpl)] = rec
                }
            }
        }
        return count
    }

    private fun compactLocked() {
        Files.createDirectories(directory)
        val tempSnapshot = directory.resolve("snapshot.ndjson.tmp")
        Files.newBufferedWriter(
            tempSnapshot,
            Charsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        ).use { writer ->
            val sortedRecords = entries.values.sortedWith(compareBy({ it.src }, { it.tgt }, { it.tpl }))
            for (rec in sortedRecords) {
                writer.write(lineJson.encodeToString(rec))
                writer.write("\n")
            }
        }
        moveReplacing(tempSnapshot, snapshotFile)
        Files.deleteIfExists(walFile)
        walAppendsSinceCompact = 0
    }

    private fun atomicWriteText(target: Path, content: String) {
        val tmp = target.resolveSibling("${target.fileName}.tmp")
        Files.writeString(
            tmp,
            content,
            Charsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        )
        moveReplacing(tmp, target)
    }

    private fun moveReplacing(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
