package dev.vibetranslate.core.diag

import dev.vibetranslate.core.provider.ManagedProviderSlot
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class DiagnosticsEventCategory {
    PIPELINE,
    PROVIDER,
    JEV,
    BOUNDARY,
    HOOK_ERROR,
    PROBE,
    UX,
    AUTH,
}

data class DiagnosticsEvent(
    val timestampMs: Long,
    val category: DiagnosticsEventCategory,
    val level: String,
    val summary: String,
    val detail: String = "",
)

data class ProviderHealthSnapshot(
    val providerId: String,
    val tier: Int,
    val available: Boolean,
    val circuitState: String,
    val calls: Long,
    val successes: Long,
    val failures: Long,
    val avgLatencyMs: Long,
    val lastLatencyMs: Long,
    val lastError: String?,
)

data class JevMetricsSnapshot(
    val calls: Long,
    val successes: Long,
    val fallbacks: Long,
    val avgLatencyMs: Long,
    val lastModelUsed: String?,
    val lastRecoveryAction: String?,
    val lastError: String?,
)

data class HookErrorRecord(
    val surface: String,
    val count: Long,
    val lastTimestampMs: Long,
    val errorClass: String,
    val message: String,
    val stackPreview: String,
)

data class ProbeResult(
    val target: String,
    val ok: Boolean,
    val latencyMs: Long,
    val detail: String,
)

data class BoundaryDiagnosticSnapshot(
    val boundaryId: String,
    val state: String,
    val dominantLanguage: String,
    val archetype: String,
    val outboundPolicy: String,
    val sampleCount: Int,
    val necessityScore: Double,
    val l2EntryCount: Int,
    val directoryPath: String,
)

data class EnvironmentDiagnosticSnapshot(
    val modVersion: String,
    val platformName: String,
    val mcVersion: String,
    val javaVersion: String,
    val osName: String,
    val osLocale: String,
    val mcLocale: String,
    val preferredLanguage: String,
    val detectedProxy: String,
    val sessionEpoch: Long,
    val l1Entries: Int,
    val l1Hits: Long,
    val l1Misses: Long,
    val l2Hits: Long,
    val bypassedCount: Long,
    val tokenDanceConnected: Boolean,
    val openRouterConnected: Boolean,
    val developerMode: Boolean,
    val liveTraceEnabled: Boolean,
    val activeBoundary: BoundaryDiagnosticSnapshot,
    val packBoundary: BoundaryDiagnosticSnapshot,
)

/**
 * Pure-Kotlin, zero-blocking diagnostics telemetry recorder, secret sanitizer,
 * Markdown report generator, and cross-platform OS file reveal utility.
 *
 * Security (Iron Rule #4): Every recorded event and exported report passes through [sanitizeSecrets]
 * so API keys, Bearer tokens, and OAuth credentials are never leaked to logs or reports.
 */
class DiagnosticsRecorder(
    private val maxEvents: Int = 160,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    @Volatile var traceSink: ((String) -> Unit)? = null,
) {
    private class MutableProviderStats {
        val calls = AtomicLong(0L)
        val successes = AtomicLong(0L)
        val failures = AtomicLong(0L)
        val totalLatencyMs = AtomicLong(0L)
        @Volatile var lastLatencyMs: Long = 0L
        @Volatile var lastError: String? = null
    }

    private class MutableHookError(
        val surface: String,
        val count: AtomicLong = AtomicLong(0L),
        @Volatile var lastTimestampMs: Long = 0L,
        @Volatile var errorClass: String = "",
        @Volatile var message: String = "",
        @Volatile var stackPreview: String = "",
    )

    val l1Hits = AtomicLong(0L)
    val l1Misses = AtomicLong(0L)
    val l2Hits = AtomicLong(0L)
    val bypassedCount = AtomicLong(0L)

    private val jevCalls = AtomicLong(0L)
    private val jevSuccesses = AtomicLong(0L)
    private val jevFallbacks = AtomicLong(0L)
    private val jevTotalLatencyMs = AtomicLong(0L)
    @Volatile private var jevLastModel: String? = null
    @Volatile private var jevLastRecovery: String? = null
    @Volatile private var jevLastError: String? = null

    @Volatile
    var liveTraceEnabled: Boolean = false

    private val providerStats = ConcurrentHashMap<String, MutableProviderStats>()
    private val hookErrors = ConcurrentHashMap<String, MutableHookError>()
    private val eventsLock = Any()
    private val recentEvents = ArrayDeque<DiagnosticsEvent>(maxEvents)
    private val notableIssues = ArrayDeque<DiagnosticsEvent>(40)
    private val recentSamples = ArrayDeque<Pair<String, String>>(16)

    @Volatile
    private var latestProbes: List<ProbeResult> = emptyList()

    fun recordTranslatedSample(source: String, translated: String) {
        val s = sanitizeSecrets(source).replace("\n", " ").take(90)
        val t = sanitizeSecrets(translated).replace("\n", " ").take(90)
        synchronized(eventsLock) {
            if (recentSamples.size >= 16) {
                recentSamples.removeFirst()
            }
            recentSamples.addLast(s to t)
        }
    }

    fun recordL1Hit() {
        l1Hits.incrementAndGet()
    }

    fun recordL1Miss() {
        l1Misses.incrementAndGet()
    }

    fun recordL2Hit() {
        l2Hits.incrementAndGet()
    }

    fun recordBypassed() {
        bypassedCount.incrementAndGet()
    }

    fun recordProviderCall(
        providerId: String,
        success: Boolean,
        latencyMs: Long,
        error: String? = null,
        batchSize: Int = 1,
    ) {
        val stats = providerStats.computeIfAbsent(providerId) { MutableProviderStats() }
        stats.calls.incrementAndGet()
        stats.totalLatencyMs.addAndGet(latencyMs.coerceAtLeast(0L))
        stats.lastLatencyMs = latencyMs.coerceAtLeast(0L)
        if (success) {
            stats.successes.incrementAndGet()
            recordEvent(
                category = DiagnosticsEventCategory.PROVIDER,
                level = "INFO",
                summary = "$providerId OK (${latencyMs}ms, x$batchSize)",
            )
        } else {
            stats.failures.incrementAndGet()
            val cleanErr = sanitizeSecrets(error.orEmpty()).take(180)
            stats.lastError = cleanErr
            recordEvent(
                category = DiagnosticsEventCategory.PROVIDER,
                level = "WARN",
                summary = "$providerId FAIL (${latencyMs}ms)",
                detail = cleanErr,
            )
        }
    }

    fun recordJevCall(
        operation: String,
        modelUsed: String?,
        success: Boolean,
        latencyMs: Long,
        recoveryAction: String? = null,
        error: String? = null,
    ) {
        jevCalls.incrementAndGet()
        jevTotalLatencyMs.addAndGet(latencyMs.coerceAtLeast(0L))
        if (!modelUsed.isNullOrBlank()) {
            jevLastModel = modelUsed
        }
        if (!recoveryAction.isNullOrBlank()) {
            jevLastRecovery = recoveryAction
        }
        if (success) {
            jevSuccesses.incrementAndGet()
            recordEvent(
                category = DiagnosticsEventCategory.JEV,
                level = "INFO",
                summary = "Jev $operation OK via ${modelUsed ?: "unknown"} (${latencyMs}ms)",
            )
        } else {
            jevFallbacks.incrementAndGet()
            val cleanErr = sanitizeSecrets(error.orEmpty()).take(180)
            jevLastError = cleanErr
            recordEvent(
                category = DiagnosticsEventCategory.JEV,
                level = "WARN",
                summary = "Jev $operation fallback (${latencyMs}ms)${if (!recoveryAction.isNullOrBlank()) " [$recoveryAction]" else ""}",
                detail = cleanErr,
            )
        }
    }

    fun recordHookError(surface: String, throwable: Throwable) {
        val now = clockMillis()
        val rec = hookErrors.computeIfAbsent(surface) { MutableHookError(surface) }
        val newCount = rec.count.incrementAndGet()
        rec.lastTimestampMs = now
        rec.errorClass = throwable::class.java.simpleName.ifBlank { throwable::class.java.name }
        rec.message = sanitizeSecrets(throwable.message ?: "(no message)").take(200)
        rec.stackPreview = throwable.stackTrace
            .take(6)
            .joinToString("\n") { "  at ${it.className}.${it.methodName}(${it.fileName}:${it.lineNumber})" }

        if (newCount <= 3 || newCount % 25L == 0L) {
            recordEvent(
                category = DiagnosticsEventCategory.HOOK_ERROR,
                level = "ERROR",
                summary = "Hook[$surface] #${newCount}: ${rec.errorClass}",
                detail = rec.message,
            )
        }
    }

    fun recordEvent(
        category: DiagnosticsEventCategory,
        level: String,
        summary: String,
        detail: String = "",
    ) {
        val cleanSummary = sanitizeSecrets(summary).take(220)
        val cleanDetail = sanitizeSecrets(detail).take(320)
        val ev = DiagnosticsEvent(
            timestampMs = clockMillis(),
            category = category,
            level = level,
            summary = cleanSummary,
            detail = cleanDetail,
        )
        synchronized(eventsLock) {
            if (recentEvents.size >= maxEvents) {
                recentEvents.removeFirst()
            }
            recentEvents.addLast(ev)
            if (level == "WARN" || level == "ERROR") {
                if (notableIssues.size >= 40) {
                    notableIssues.removeFirst()
                }
                notableIssues.addLast(ev)
            }
        }
        if (liveTraceEnabled) {
            val line = buildString {
                append("[Vibe Trace][").append(category.name).append("][").append(level).append("] ")
                append(cleanSummary)
                if (cleanDetail.isNotEmpty()) {
                    append(" | ").append(cleanDetail)
                }
            }
            runCatching { traceSink?.invoke(line) }
        }
    }

    fun updateProbeResults(results: List<ProbeResult>) {
        latestProbes = results.map {
            it.copy(detail = sanitizeSecrets(it.detail).take(200))
        }
        val okCount = results.count { it.ok }
        recordEvent(
            category = DiagnosticsEventCategory.PROBE,
            level = if (okCount == results.size) "INFO" else "WARN",
            summary = "Connectivity probe finished: $okCount/${results.size} reachable",
            detail = results.joinToString("; ") { "${it.target}=${if (it.ok) "${it.latencyMs}ms" else "FAIL"}" },
        )
    }

    fun latestProbeResults(): List<ProbeResult> = latestProbes

    fun snapshotProviders(slots: List<ManagedProviderSlot>): List<ProviderHealthSnapshot> {
        return slots.map { slot ->
            val id = slot.provider.id
            val stats = providerStats[id]
            val calls = stats?.calls?.get() ?: 0L
            val totalMs = stats?.totalLatencyMs?.get() ?: 0L
            ProviderHealthSnapshot(
                providerId = id,
                tier = slot.provider.tier,
                available = runCatching { slot.provider.isAvailable() }.getOrDefault(false),
                circuitState = slot.circuitBreaker.state.name,
                calls = calls,
                successes = stats?.successes?.get() ?: 0L,
                failures = stats?.failures?.get() ?: 0L,
                avgLatencyMs = if (calls > 0L) totalMs / calls else 0L,
                lastLatencyMs = stats?.lastLatencyMs ?: 0L,
                lastError = stats?.lastError,
            )
        }
    }

    fun snapshotJev(): JevMetricsSnapshot {
        val calls = jevCalls.get()
        val totalMs = jevTotalLatencyMs.get()
        return JevMetricsSnapshot(
            calls = calls,
            successes = jevSuccesses.get(),
            fallbacks = jevFallbacks.get(),
            avgLatencyMs = if (calls > 0L) totalMs / calls else 0L,
            lastModelUsed = jevLastModel,
            lastRecoveryAction = jevLastRecovery,
            lastError = jevLastError,
        )
    }

    fun snapshotHookErrors(): List<HookErrorRecord> {
        return hookErrors.values
            .map {
                HookErrorRecord(
                    surface = it.surface,
                    count = it.count.get(),
                    lastTimestampMs = it.lastTimestampMs,
                    errorClass = it.errorClass,
                    message = it.message,
                    stackPreview = it.stackPreview,
                )
            }
            .sortedByDescending { it.lastTimestampMs }
    }

    fun snapshotEvents(limit: Int = maxEvents): List<DiagnosticsEvent> = synchronized(eventsLock) {
        if (recentEvents.isEmpty()) return emptyList()
        recentEvents.toList().takeLast(limit.coerceAtLeast(1)).reversed()
    }

    fun buildMarkdownReport(
        env: EnvironmentDiagnosticSnapshot,
        providers: List<ProviderHealthSnapshot>,
    ): String {
        val generatedAt = TIME_FMT.format(Instant.ofEpochMilli(clockMillis()).atZone(ZoneId.systemDefault()))
        val jev = snapshotJev()
        val errors = snapshotHookErrors()
        val events = snapshotEvents(80)
        val warnings = synchronized(eventsLock) { notableIssues.toList().reversed() }
        val samples = synchronized(eventsLock) { recentSamples.toList().reversed() }
        val probes = latestProbeResults()
        val totalLookups = env.l1Hits + env.l1Misses
        val hitRate = if (totalLookups > 0L) {
            "%.1f%%".format((env.l1Hits.toDouble() * 100.0) / totalLookups.toDouble())
        } else {
            "N/A"
        }

        val findings = ArrayList<String>()
        if (env.activeBoundary.state == "DORMANT") {
            findings.add("Active boundary `${env.activeBoundary.boundaryId}` is `DORMANT` (dominant=`${env.activeBoundary.dominantLanguage}`) — translation is currently bypassed.")
        }
        for (p in providers) {
            if (p.circuitState != "CLOSED") {
                findings.add("Provider `${p.providerId}` circuit is `${p.circuitState}` (failures=${p.failures}, lastError=${p.lastError ?: "-"}).")
            } else if (p.failures > 0L) {
                findings.add("Provider `${p.providerId}` had ${p.failures}/${p.calls} failures (last: ${p.lastError ?: "-"}).")
            }
        }
        if (jev.fallbacks > 0L) {
            findings.add("System 1 Jev had ${jev.fallbacks}/${jev.calls} fallbacks (lastError=${jev.lastError ?: "-"}, recovery=${jev.lastRecoveryAction ?: "none"}).")
        }
        if (errors.isNotEmpty()) {
            findings.add("${errors.size} Hook exception surfaces recorded (see Captured Hook Errors below).")
        }
        val pipelineWarns = warnings.count { it.category == DiagnosticsEventCategory.PIPELINE }
        if (pipelineWarns > 0) {
            findings.add("$pipelineWarns pipeline warnings recorded (check Notable Warnings & Errors below).")
        }

        val raw = buildString {
            appendLine("# Vibe Translate Diagnostics Report")
            appendLine()
            appendLine("## Key Findings (Auto-Summary)")
            appendLine()
            if (findings.isEmpty()) {
                appendLine("- All systems nominal (0 hook errors, all provider circuits `CLOSED`, active boundary `${env.activeBoundary.state}`).")
            } else {
                for (f in findings) {
                    appendLine("- $f")
                }
            }
            appendLine()
            appendLine("## Environment")
            appendLine()
            appendLine("- **Generated At**: `$generatedAt`")
            appendLine("- **Mod Version**: `${env.modVersion}`")
            appendLine("- **Platform / Loader**: `${env.platformName}`")
            appendLine("- **Minecraft Version**: `${env.mcVersion}`")
            appendLine("- **Java Runtime**: `${env.javaVersion}`")
            appendLine("- **OS**: `${env.osName}`")
            appendLine("- **Locales**: OS=`${env.osLocale}`, MC=`${env.mcLocale}`, Preferred=`${env.preferredLanguage}`")
            appendLine("- **Detected Proxy**: `${env.detectedProxy}`")
            appendLine("- **Session Epoch**: `${env.sessionEpoch}` | **DevMode**: `${env.developerMode}` | **LiveTrace**: `${env.liveTraceEnabled}`")
            appendLine("- **Auth Connections**: TokenDance Jev=`${env.tokenDanceConnected}`, OpenRouter Free=`${env.openRouterConnected}` (credentials strictly omitted)")
            appendLine()
            appendLine("## Cache & Pipeline Summary")
            appendLine()
            appendLine("| Metric | Value |")
            appendLine("| :--- | :--- |")
            appendLine("| L1 Entries | `${env.l1Entries}` |")
            appendLine("| L1 Hits / Misses (Hit Rate) | `${env.l1Hits}` / `${env.l1Misses}` (`$hitRate`) |")
            appendLine("| L2 Persistent Hits | `${env.l2Hits}` |")
            appendLine("| System 0 Bypassed | `${env.bypassedCount}` |")
            appendLine()
            appendLine("## Active Boundaries")
            appendLine()
            appendLine("| Role | Boundary ID | State | Dominant | Archetype | Outbound Policy | Samples | L2 Entries |")
            appendLine("| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |")
            appendBoundaryRow("Dynamic (Server/World)", env.activeBoundary)
            appendBoundaryRow("Static Modpack", env.packBoundary)
            appendLine()
            appendLine("- Active Boundary Dir: `${env.activeBoundary.directoryPath}`")
            appendLine("- Pack Boundary Dir: `${env.packBoundary.directoryPath}`")
            appendLine()
            appendLine("## System 2 Translation Providers")
            appendLine()
            appendLine("| Provider | Tier | Available | Circuit | Calls | OK | Fail | Avg ms | Last ms | Last Error |")
            appendLine("| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |")
            for (p in providers) {
                val errCell = (p.lastError ?: "-").replace("|", "\\|").replace("\n", " ")
                appendLine(
                    "| `${p.providerId}` | T${p.tier} | `${p.available}` | `${p.circuitState}` | ${p.calls} | ${p.successes} | ${p.failures} | ${p.avgLatencyMs} | ${p.lastLatencyMs} | $errCell |",
                )
            }
            appendLine()
            appendLine("## System 1 Decision Engine (Jev / LocalHeuristic)")
            appendLine()
            appendLine("- **Calls**: `${jev.calls}` (Success: `${jev.successes}`, Fallback: `${jev.fallbacks}`, Avg Latency: `${jev.avgLatencyMs}ms`)")
            appendLine("- **Last Jev Model**: `${jev.lastModelUsed ?: "none (LocalHeuristic)"}`")
            appendLine("- **Last Recovery Action**: `${jev.lastRecoveryAction ?: "none"}`")
            appendLine("- **Last Error**: `${jev.lastError ?: "none"}`")
            appendLine()

            if (probes.isNotEmpty()) {
                appendLine("## Latest Connectivity Probe")
                appendLine()
                appendLine("| Target | Status | Latency | Detail |")
                appendLine("| :--- | :--- | :--- | :--- |")
                for (pr in probes) {
                    val status = if (pr.ok) "OK" else "FAIL"
                    appendLine("| `${pr.target}` | `$status` | `${pr.latencyMs}ms` | ${pr.detail.replace("|", "\\|")} |")
                }
                appendLine()
            }

            appendLine("## Captured Hook Errors (${errors.size})")
            appendLine()
            if (errors.isEmpty()) {
                appendLine("_No hook exceptions recorded during this session._")
            } else {
                for (e in errors) {
                    val ts = TIME_FMT.format(Instant.ofEpochMilli(e.lastTimestampMs).atZone(ZoneId.systemDefault()))
                    appendLine("### `${e.surface}` (count: `${e.count}`, last: `$ts`)")
                    appendLine("```text")
                    appendLine("${e.errorClass}: ${e.message}")
                    if (e.stackPreview.isNotBlank()) {
                        appendLine(e.stackPreview)
                    }
                    appendLine("```")
                }
            }
            appendLine()
            if (warnings.isNotEmpty()) {
                appendLine("## Notable Warnings & Errors (Persistent, max 40)")
                appendLine()
                appendLine("```text")
                for (w in warnings) {
                    val ts = SHORT_TIME_FMT.format(Instant.ofEpochMilli(w.timestampMs).atZone(ZoneId.systemDefault()))
                    append("[$ts][${w.category.name}][${w.level}] ${w.summary}")
                    if (w.detail.isNotEmpty()) append(" :: ${w.detail}")
                    appendLine()
                }
                appendLine("```")
                appendLine()
            }

            if (samples.isNotEmpty()) {
                appendLine("## Recent Translated Samples (Newest First, max 16)")
                appendLine()
                appendLine("| Source Template | Translated Output |")
                appendLine("| :--- | :--- |")
                for ((src, out) in samples) {
                    appendLine("| `${src.replace("|", "\\|")}` | `${out.replace("|", "\\|")}` |")
                }
                appendLine()
            }

            appendLine("## Recent Pipeline Events (Newest First, max 80)")
            appendLine()
            if (events.isEmpty()) {
                appendLine("_No recent events recorded._")
            } else {
                appendLine("```text")
                for (ev in events) {
                    val ts = SHORT_TIME_FMT.format(Instant.ofEpochMilli(ev.timestampMs).atZone(ZoneId.systemDefault()))
                    append("[$ts][${ev.category.name}][${ev.level}] ${ev.summary}")
                    if (ev.detail.isNotEmpty()) {
                        append(" :: ${ev.detail}")
                    }
                    appendLine()
                }
                appendLine("```")
            }
        }
        return sanitizeSecrets(raw)
    }

    fun writeMarkdownReport(
        configRoot: Path,
        env: EnvironmentDiagnosticSnapshot,
        providers: List<ProviderHealthSnapshot>,
    ): Path {
        val diagDir = configRoot.resolve("diagnostics")
        Files.createDirectories(diagDir)
        val stamp = FILE_STAMP_FMT.format(Instant.ofEpochMilli(clockMillis()).atZone(ZoneId.systemDefault()))
        val targetFile = diagDir.resolve("vibe-diag-$stamp.md")
        val tmpFile = diagDir.resolve("vibe-diag-$stamp.md.tmp")
        val markdown = buildMarkdownReport(env, providers)
        Files.writeString(
            tmpFile,
            markdown,
            Charsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        )
        try {
            Files.move(tmpFile, targetFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(tmpFile, targetFile, StandardCopyOption.REPLACE_EXISTING)
        }
        recordEvent(
            category = DiagnosticsEventCategory.UX,
            level = "INFO",
            summary = "Diagnostics report exported",
            detail = targetFile.toAbsolutePath().toString(),
        )
        return targetFile.toAbsolutePath()
    }

    private fun StringBuilder.appendBoundaryRow(role: String, b: BoundaryDiagnosticSnapshot) {
        appendLine(
            "| $role | `${b.boundaryId}` | `${b.state}` | `${b.dominantLanguage}` | `${b.archetype}` | `${b.outboundPolicy}` | ${b.sampleCount} | ${b.l2EntryCount} |",
        )
    }

    companion object {
        private val TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        private val SHORT_TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
        private val FILE_STAMP_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

        private val SECRET_PATTERNS: List<Pair<Regex, String>> = listOf(
            Regex("""(?i)(Authorization\s*[:=]\s*Bearer\s+)[A-Za-z0-9._\-~+/=]+""") to "$1[REDACTED]",
            Regex("""(?i)(Bearer\s+)[A-Za-z0-9._\-~+/=]{8,}""") to "$1[REDACTED]",
            Regex("""\b(?:sk|td|or|pk|rk)[-_][A-Za-z0-9._\-]{10,}\b""") to "[REDACTED_KEY]",
            Regex("""(?i)((?:api[_-]?key|access[_-]?token|refresh[_-]?token|client[_-]?secret)\s*[:=]\s*["']?)[A-Za-z0-9._\-~+/=]{6,}""") to "$1[REDACTED]",
            Regex("""\beyJ[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}\b""") to "[REDACTED_JWT]",
        )

        /**
         * Strips Bearer tokens, API keys, JWTs, and query-param secrets from any diagnostic string.
         */
        fun sanitizeSecrets(raw: String): String {
            var out = raw
            for ((regex, replacement) in SECRET_PATTERNS) {
                out = regex.replace(out, replacement)
            }
            return out
        }

        /**
         * Opens the OS file manager (Windows Explorer / macOS Finder / Linux xdg-open)
         * and highlights [file] directly when supported by the OS.
         */
        fun revealFileInOsExplorer(file: Path): Boolean {
            val absFile = file.toAbsolutePath().normalize()
            val os = System.getProperty("os.name").orEmpty().lowercase()
            return runCatching {
                when {
                    os.contains("win") -> {
                        val winPath = absFile.toString().replace('/', File.separatorChar)
                        // IMPORTANT: On Windows, passing `"/select,$winPath"` as a single arg causes Java ProcessBuilder
                        // to wrap the entire arg in quotes when `winPath` contains spaces (e.g. `Mine In Abyss Modpack`),
                        // which breaks explorer.exe's `/select,` parser and falls back to opening Documents.
                        // Passing `"/select,"` and `winPath` as separate args produces `explorer.exe /select, "D:\...\file.md"`.
                        ProcessBuilder("explorer.exe", "/select,", winPath).start()
                    }
                    os.contains("mac") -> {
                        ProcessBuilder("open", "-R", absFile.toString()).start()
                    }
                    else -> {
                        val dir = absFile.parent ?: absFile
                        ProcessBuilder("xdg-open", dir.toString()).start()
                    }
                }
                true
            }.getOrDefault(false)
        }
    }
}
