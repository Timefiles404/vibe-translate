package dev.vibetranslate.core.net

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine

data class HttpRequestSpec(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    val timeoutMillis: Long = 8_000L,
)

data class HttpResponseData(
    val statusCode: Int,
    val body: String,
    val headers: Map<String, List<String>> = emptyMap(),
) {
    val isSuccess: Boolean get() = statusCode in 200..299
}

interface HttpTransport {
    suspend fun execute(request: HttpRequestSpec): HttpResponseData
}

/**
 * System Proxy Detector for optional failover routing:
 * 1. Never proxies loopback (`127.0.0.1`, `localhost`, `[::1]`) so local PKCE callbacks stay direct.
 * 2. Detects JVM `-Dhttps.proxyHost`, `HTTPS_PROXY` env vars, or Windows Registry Internet Settings
 *    (e.g. Clash/Mihomo `127.0.0.1:7890`) to supply the fallback proxy ONLY when direct connection fails.
 */
class SmartProxySelector(
    private val delegate: ProxySelector? = ProxySelector.getDefault(),
) : ProxySelector() {

    private val loopbackHosts = setOf(
        "127.0.0.1",
        "localhost",
        "[::1]",
    )

    @Volatile
    private var cachedSystemProxy: Proxy? = null

    @Volatile
    private var lastProbeMs: Long = 0L

    fun isLoopbackHost(host: String): Boolean {
        val h = host.lowercase()
        return h.isEmpty() || h in loopbackHosts
    }

    fun hasSystemProxy(): Boolean {
        val sampleUri = URI.create("https://index-translate.bilibili.com/v1")
        return select(sampleUri).any { it.type() != Proxy.Type.DIRECT }
    }

    override fun select(uri: URI?): List<Proxy> {
        if (uri == null) return listOf(Proxy.NO_PROXY)
        val host = uri.host?.lowercase().orEmpty()
        if (isLoopbackHost(host)) {
            return listOf(Proxy.NO_PROXY)
        }

        // 1. Check standard JVM ProxySelector first
        val fromJvm = runCatching { delegate?.select(uri) }.getOrNull()
            ?.filter { it.type() != Proxy.Type.DIRECT }
            .orEmpty()
        if (fromJvm.isNotEmpty()) return fromJvm

        // 2. Check environment variables / Windows Registry Internet Settings
        val detected = detectLocalSystemProxy()
        return if (detected != null) listOf(detected, Proxy.NO_PROXY) else listOf(Proxy.NO_PROXY)
    }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
        delegate?.connectFailed(uri, sa, ioe)
    }

    /**
     * Human-readable summary of the detected fallback proxy.
     */
    fun describeActiveProxy(): String {
        val sampleUri = URI.create("https://index-translate.bilibili.com/v1")
        val selected = runCatching { select(sampleUri) }.getOrDefault(listOf(Proxy.NO_PROXY))
        val first = selected.firstOrNull() ?: Proxy.NO_PROXY
        return if (first.type() == Proxy.Type.DIRECT) {
            "none"
        } else {
            "${first.type()} ${first.address()}"
        }
    }

    private fun detectLocalSystemProxy(): Proxy? {
        val now = System.currentTimeMillis()
        if (now - lastProbeMs < 30_000L) return cachedSystemProxy
        lastProbeMs = now

        val envProxy = System.getenv("HTTPS_PROXY")
            ?: System.getenv("https_proxy")
            ?: System.getenv("HTTP_PROXY")
            ?: System.getenv("http_proxy")
        parseHostPort(envProxy)?.let {
            cachedSystemProxy = it
            return it
        }

        if (System.getProperty("os.name").orEmpty().lowercase().contains("win")) {
            val winProxy = readWindowsRegistryProxy()
            cachedSystemProxy = winProxy
            return winProxy
        }
        return null
    }

    private fun readWindowsRegistryProxy(): Proxy? {
        return runCatching {
            val proc = ProcessBuilder(
                "reg",
                "query",
                """HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings""",
            ).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            val enabled = Regex("""ProxyEnable\s+REG_DWORD\s+0x1""", RegexOption.IGNORE_CASE).containsMatchIn(out)
            if (!enabled) return null
            val serverMatch = Regex("""ProxyServer\s+REG_SZ\s+(\S+)""", RegexOption.IGNORE_CASE).find(out)
                ?: return null
            parseHostPort(serverMatch.groupValues[1])
        }.getOrNull()
    }

    private fun parseHostPort(raw: String?): Proxy? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim()
            .substringAfter("http://")
            .substringAfter("https://")
            .substringBefore('/')
        val idx = cleaned.lastIndexOf(':')
        if (idx <= 0) return null
        val host = cleaned.substring(0, idx)
        val port = cleaned.substring(idx + 1).toIntOrNull() ?: return null
        return Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
    }
}

/**
 * Pure-Kotlin Direct-First, Per-Host Sticky Proxy Failover Router.
 *
 * Contract:
 * 1. Loopback hosts ALWAYS go direct (never proxied).
 * 2. External hosts ALWAYS attempt DIRECT (bypassing system proxy) by default.
 * 3. Only when DIRECT fails with a transport/connect/timeout error AND a fallback proxy exists,
 *    retries through the proxy and remembers that host as sticky-proxy for [stickyTtlMillis] (default 15 min).
 * 4. If a sticky-proxy host later fails on the proxy (e.g., user turned off VPN/Clash),
 *    evicts stickiness and fails back to DIRECT seamlessly.
 */
class StickyDirectFirstTransport(
    private val directTransport: HttpTransport,
    private val proxyTransport: HttpTransport,
    private val isProxyAvailable: () -> Boolean,
    private val stickyTtlMillis: Long = 15 * 60_000L,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) : HttpTransport {

    private val loopbackHosts = setOf("127.0.0.1", "localhost", "[::1]")
    private val stickyProxyUntilMs = ConcurrentHashMap<String, Long>()

    fun stickyHostsSnapshot(): List<String> {
        val now = clockMillis()
        stickyProxyUntilMs.entries.removeIf { it.value <= now }
        return stickyProxyUntilMs.keys.sorted()
    }

    fun isHostStuckToProxy(host: String): Boolean {
        val h = host.lowercase()
        val until = stickyProxyUntilMs[h] ?: return false
        if (clockMillis() >= until) {
            stickyProxyUntilMs.remove(h, until)
            return false
        }
        return true
    }

    override suspend fun execute(request: HttpRequestSpec): HttpResponseData {
        val host = runCatching { URI.create(request.url).host?.lowercase().orEmpty() }.getOrDefault("")
        if (host.isEmpty() || host in loopbackHosts) {
            return directTransport.execute(request)
        }

        val now = clockMillis()
        val stuckToProxy = isHostStuckToProxy(host)

        if (stuckToProxy && isProxyAvailable()) {
            try {
                val resp = proxyTransport.execute(request)
                stickyProxyUntilMs[host] = clockMillis() + stickyTtlMillis
                return resp
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                // Proxy became unreachable (e.g. user disabled proxy) -> unstick & fail back to DIRECT
                stickyProxyUntilMs.remove(host)
                return directTransport.execute(request)
            }
        }

        // Default path: bypass proxy and try DIRECT first!
        try {
            return directTransport.execute(request)
        } catch (directError: Throwable) {
            if (directError is CancellationException) throw directError
            if (!isProxyAvailable()) throw directError

            // Direct failed -> transparently fail over to system proxy and stick this host on success
            val resp = proxyTransport.execute(request)
            stickyProxyUntilMs[host] = now + stickyTtlMillis
            return resp
        }
    }
}

class JdkHttpClientTransport(
    val proxySelector: SmartProxySelector = SmartProxySelector(),
    private val directClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(2_500L))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .proxy(ProxySelector.of(null)) // Strictly DIRECT (bypasses system/JVM proxy)
        .build(),
    private val proxyClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .proxy(proxySelector)
        .build(),
) : HttpTransport {

    private val router = StickyDirectFirstTransport(
        directTransport = object : HttpTransport {
            override suspend fun execute(request: HttpRequestSpec): HttpResponseData =
                executeOnClient(directClient, request)
        },
        proxyTransport = object : HttpTransport {
            override suspend fun execute(request: HttpRequestSpec): HttpResponseData =
                executeOnClient(proxyClient, request)
        },
        isProxyAvailable = { proxySelector.hasSystemProxy() },
    )

    override suspend fun execute(request: HttpRequestSpec): HttpResponseData = router.execute(request)

    fun describeRoutingSummary(): String {
        val fallback = proxySelector.describeActiveProxy()
        val sticky = router.stickyHostsSnapshot()
        return buildString {
            append("DIRECT-first")
            if (fallback != "none") {
                append(" (备选代理: ").append(fallback)
                if (sticky.isNotEmpty()) {
                    append("; 粘性走代理: ").append(sticky.joinToString(", "))
                }
                append(")")
            } else {
                append(" (无系统代理)")
            }
        }
    }

    private suspend fun executeOnClient(client: HttpClient, request: HttpRequestSpec): HttpResponseData {
        val builder = HttpRequest.newBuilder()
            .uri(URI.create(request.url))
            .timeout(Duration.ofMillis(request.timeoutMillis.coerceAtLeast(100L)))

        request.headers.forEach { (k, v) -> builder.header(k, v) }

        val publisher = if (request.body != null) {
            HttpRequest.BodyPublishers.ofString(request.body, Charsets.UTF_8)
        } else {
            HttpRequest.BodyPublishers.noBody()
        }
        builder.method(request.method.uppercase(), publisher)

        val jdkRequest = builder.build()
        return suspendCancellableCoroutine { cont ->
            val future = client.sendAsync(jdkRequest, HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
            cont.invokeOnCancellation { future.cancel(true) }
            future.whenComplete { response, error ->
                if (error != null) {
                    val cause = error.cause ?: error
                    if (cont.isActive) cont.resumeWithException(cause)
                } else if (response != null) {
                    if (cont.isActive) {
                        cont.resume(
                            HttpResponseData(
                                statusCode = response.statusCode(),
                                body = response.body() ?: "",
                                headers = response.headers().map(),
                            ),
                        )
                    }
                }
            }
        }
    }
}
