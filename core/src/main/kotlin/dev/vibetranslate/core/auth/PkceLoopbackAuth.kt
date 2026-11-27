package dev.vibetranslate.core.auth

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.vibetranslate.core.net.HttpRequestSpec
import dev.vibetranslate.core.net.HttpTransport
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * RFC 7636 S256 PKCE challenge generator.
 */
object PkceCodec {
    private val secureRandom = SecureRandom()
    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()

    data class PkcePair(
        val codeVerifier: String,
        val codeChallenge: String,
        val state: String,
    )

    fun generate(): PkcePair {
        val verifierBytes = ByteArray(48) // Produces 64 Base64URL chars (within RFC 7636 43..128)
        secureRandom.nextBytes(verifierBytes)
        val verifier = urlEncoder.encodeToString(verifierBytes)
        val challenge = computeS256Challenge(verifier)

        val stateBytes = ByteArray(24)
        secureRandom.nextBytes(stateBytes)
        val state = urlEncoder.encodeToString(stateBytes)

        return PkcePair(
            codeVerifier = verifier,
            codeChallenge = challenge,
            state = state,
        )
    }

    fun computeS256Challenge(codeVerifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(codeVerifier.toByteArray(Charsets.US_ASCII))
        return urlEncoder.encodeToString(digest)
    }
}

@Serializable
data class StoredCredential(
    val providerId: AuthProviderId,
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresAtEpochMs: Long? = null,
    val obtainedAtEpochMs: Long,
) {
    fun isValid(nowEpochMs: Long = System.currentTimeMillis()): Boolean {
        if (accessToken.isBlank()) return false
        val exp = expiresAtEpochMs ?: return true
        return nowEpochMs + 30_000L < exp
    }
}

@Serializable
private data class CredentialBundle(
    val credentials: Map<AuthProviderId, StoredCredential> = emptyMap(),
)

/**
 * Local-only credential store persisted under `<configDir>/auth/credentials.json`.
 */
class CredentialStore(
    configRootDir: Path,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    private val authDir: Path = configRootDir.resolve("auth")
    private val credentialsFile: Path = authDir.resolve("credentials.json")
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    private val cache = ConcurrentHashMap<AuthProviderId, StoredCredential>()
    private val ioLock = Any()

    @Volatile
    private var loaded = false

    fun ensureLoaded() {
        if (loaded) return
        synchronized(ioLock) {
            if (loaded) return
            if (Files.exists(credentialsFile)) {
                runCatching {
                    val bundle = json.decodeFromString<CredentialBundle>(
                        Files.readString(credentialsFile, Charsets.UTF_8),
                    )
                    cache.putAll(bundle.credentials)
                }
            }
            loaded = true
        }
    }

    fun getValidToken(providerId: AuthProviderId): String? {
        ensureLoaded()
        val cred = cache[providerId] ?: return null
        return if (cred.isValid(clockMillis())) cred.accessToken else null
    }

    fun putCredential(credential: StoredCredential) {
        ensureLoaded()
        cache[credential.providerId] = credential
        persistLocked()
    }

    fun removeCredential(providerId: AuthProviderId) {
        ensureLoaded()
        cache.remove(providerId)
        persistLocked()
    }

    private fun persistLocked() {
        synchronized(ioLock) {
            Files.createDirectories(authDir)
            val tmp = credentialsFile.resolveSibling("credentials.json.tmp")
            val payload = json.encodeToString(CredentialBundle(HashMap(cache)))
            Files.writeString(
                tmp,
                payload,
                Charsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE,
            )
            // Best-effort owner-only permissions on POSIX systems
            runCatching {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"))
            }
            try {
                Files.move(tmp, credentialsFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp, credentialsFile, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}

/**
 * RFC 8252 + RFC 7636 Loopback OAuth 2.0 PKCE authenticator using JDK HttpServer on `127.0.0.1:{randomPort}/callback`.
 */
class LoopbackPkceAuthenticator(
    private val httpTransport: HttpTransport,
    private val credentialStore: CredentialStore,
    private val ttlMillis: Long = 180_000L,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    sealed interface AuthOutcome {
        data class Success(val credential: StoredCredential) : AuthOutcome
        data class EndpointNotConfigured(val providerName: String) : AuthOutcome
        data class Failed(val reason: String) : AuthOutcome
    }

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun authenticate(
        endpointConfig: OAuthEndpointConfig,
        openBrowser: (authorizationUrl: String) -> Unit,
    ): AuthOutcome {
        if (!endpointConfig.isConfigured) {
            return AuthOutcome.EndpointNotConfigured(endpointConfig.displayName)
        }

        val pkce = PkceCodec.generate()
        val callbackDeferred = CompletableDeferred<Result<String>>()
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "vibetranslate-pkce-loopback").apply { isDaemon = true }
        }

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        val boundPort = server.address.port
        val redirectUri = "http://127.0.0.1:$boundPort/callback"

        server.createContext("/callback") { exchange ->
            handleCallback(exchange, endpointConfig, pkce.state, callbackDeferred)
        }

        try {
            server.start()
            val fullAuthUrl = buildAuthorizationUrl(endpointConfig, redirectUri, pkce)
            openBrowser(fullAuthUrl)

            val codeResult = withTimeout(ttlMillis) {
                callbackDeferred.await()
            }
            val authCode = codeResult.getOrElse { err ->
                return AuthOutcome.Failed(err.message ?: "OAuth callback failed")
            }

            return exchangeCodeForToken(endpointConfig, authCode, redirectUri, pkce.codeVerifier)
        } catch (e: Exception) {
            return AuthOutcome.Failed(e.message ?: "PKCE authorization timed out or was cancelled")
        } finally {
            runCatching { server.stop(0) }
            executor.shutdownNow()
        }
    }

    internal fun buildAuthorizationUrl(
        config: OAuthEndpointConfig,
        redirectUri: String,
        pkce: PkceCodec.PkcePair,
    ): String {
        val params = LinkedHashMap<String, String>()
        when (config.exchangeStyle) {
            TokenExchangeStyle.OPENROUTER_JSON_PKCE -> {
                val callbackWithState = "$redirectUri?state=${urlEncode(pkce.state)}"
                params["callback_url"] = callbackWithState
                params["code_challenge"] = pkce.codeChallenge
                params["code_challenge_method"] = "S256"
            }
            TokenExchangeStyle.TOKENDANCE_JSON_PKCE -> {
                val callbackWithState = "$redirectUri?state=${urlEncode(pkce.state)}"
                params["callback_url"] = callbackWithState
                params["code_challenge"] = pkce.codeChallenge
                params["code_challenge_method"] = "S256"
                config.appUrl?.takeIf { it.isNotBlank() }?.let { params["app_url"] = it }
                config.keyName?.takeIf { it.isNotBlank() }?.let { params["key_name"] = it }
            }
            TokenExchangeStyle.OAUTH2_FORM_PKCE -> {
                params["response_type"] = "code"
                params["client_id"] = config.clientId.orEmpty()
                params["redirect_uri"] = redirectUri
                params["code_challenge"] = pkce.codeChallenge
                params["code_challenge_method"] = "S256"
                params["state"] = pkce.state
                if (config.scopes.isNotEmpty()) {
                    params["scope"] = config.scopes.joinToString(" ")
                }
            }
        }
        val query = params.entries.joinToString("&") { "${urlEncode(it.key)}=${urlEncode(it.value)}" }
        val separator = if (config.authorizationUrl.contains('?')) "&" else "?"
        return "${config.authorizationUrl}$separator$query"
    }

    private fun handleCallback(
        exchange: HttpExchange,
        config: OAuthEndpointConfig,
        expectedState: String,
        deferred: CompletableDeferred<Result<String>>,
    ) {
        try {
            val queryParams = parseQuery(exchange.requestURI)
            val error = queryParams["error"]
            if (!error.isNullOrBlank()) {
                respondHtml(exchange, 400, "Authorization Cancelled", "You may close this tab and return to Minecraft.")
                deferred.complete(Result.failure(IllegalStateException("OAuth error: $error")))
                return
            }

            val receivedState = queryParams["state"]
            if (receivedState != expectedState) {
                respondHtml(exchange, 400, "Invalid State", "State mismatch detected. Please try again from Minecraft.")
                deferred.complete(Result.failure(SecurityException("OAuth CSRF state mismatch")))
                return
            }

            val code = queryParams["code"]
            if (code.isNullOrBlank()) {
                respondHtml(exchange, 400, "Missing Code", "No authorization code was returned.")
                deferred.complete(Result.failure(IllegalArgumentException("Missing authorization code")))
                return
            }

            respondHtml(
                exchange,
                200,
                "Vibe Translate Connected",
                "Connected to ${config.displayName}. You can close this window and return to Minecraft.",
            )
            deferred.complete(Result.success(code))
        } catch (t: Throwable) {
            deferred.complete(Result.failure(t))
        }
    }

    private suspend fun exchangeCodeForToken(
        config: OAuthEndpointConfig,
        code: String,
        redirectUri: String,
        codeVerifier: String,
    ): AuthOutcome {
        val requestSpec = when (config.exchangeStyle) {
            TokenExchangeStyle.OPENROUTER_JSON_PKCE,
            TokenExchangeStyle.TOKENDANCE_JSON_PKCE,
            -> {
                val jsonBody = buildJsonObject {
                    put("code", code)
                    put("code_verifier", codeVerifier)
                    put("code_challenge_method", "S256")
                }.toString()
                HttpRequestSpec(
                    method = "POST",
                    url = config.tokenUrl,
                    headers = mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
                    body = jsonBody,
                    timeoutMillis = 10_000L,
                )
            }
            TokenExchangeStyle.OAUTH2_FORM_PKCE -> {
                val form = buildMap {
                    put("grant_type", "authorization_code")
                    put("code", code)
                    put("redirect_uri", redirectUri)
                    put("code_verifier", codeVerifier)
                    if (!config.clientId.isNullOrBlank()) put("client_id", config.clientId)
                }.entries.joinToString("&") { "${urlEncode(it.key)}=${urlEncode(it.value)}" }

                HttpRequestSpec(
                    method = "POST",
                    url = config.tokenUrl,
                    headers = mapOf(
                        "Content-Type" to "application/x-www-form-urlencoded",
                        "Accept" to "application/json",
                    ),
                    body = form,
                    timeoutMillis = 10_000L,
                )
            }
        }

        val response = httpTransport.execute(requestSpec)
        if (!response.isSuccess) {
            return AuthOutcome.Failed("Token exchange HTTP ${response.statusCode}")
        }

        val obj = runCatching { json.parseToJsonElement(response.body) as? JsonObject }.getOrNull()
            ?: return AuthOutcome.Failed("Malformed JSON from token endpoint")

        val accessToken = obj["access_token"]?.jsonPrimitive?.content
            ?: obj["key"]?.jsonPrimitive?.content
            ?: obj["api_key"]?.jsonPrimitive?.content
            ?: return AuthOutcome.Failed("No access_token or key present in token response")

        val refreshToken = obj["refresh_token"]?.jsonPrimitive?.content
        val expiresInSec = obj["expires_in"]?.jsonPrimitive?.content?.toLongOrNull()
        val now = clockMillis()
        val credential = StoredCredential(
            providerId = config.providerId,
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtEpochMs = expiresInSec?.let { now + it * 1000L },
            obtainedAtEpochMs = now,
        )
        credentialStore.putCredential(credential)
        return AuthOutcome.Success(credential)
    }

    private fun parseQuery(uri: URI): Map<String, String> {
        val raw = uri.rawQuery ?: return emptyMap()
        return raw.split('&')
            .mapNotNull { pair ->
                if (pair.isBlank()) return@mapNotNull null
                val idx = pair.indexOf('=')
                if (idx < 0) {
                    URLDecoder.decode(pair, Charsets.UTF_8) to ""
                } else {
                    val k = URLDecoder.decode(pair.substring(0, idx), Charsets.UTF_8)
                    val v = URLDecoder.decode(pair.substring(idx + 1), Charsets.UTF_8)
                    k to v
                }
            }
            .toMap()
    }

    private fun respondHtml(exchange: HttpExchange, status: Int, title: String, message: String) {
        val html = """
            <!DOCTYPE html>
            <html lang="en">
            <head><meta charset="utf-8"><title>$title</title>
            <style>body{font-family:system-ui,sans-serif;background:#121417;color:#e6edf3;display:flex;align-items:center;justify-content:center;height:100vh;margin:0}
            .card{background:#1b1f24;padding:32px 40px;border-radius:14px;border:1px solid #30363d;text-align:center;max-width:420px}</style>
            </head>
            <body><div class="card"><h2>$title</h2><p>$message</p></div></body>
            </html>
        """.trimIndent()
        val bytes = html.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

    companion object {
        /**
         * Safely opens an `http`/`https` authorization URI in the OS default browser using pure `java.base`
         * `ProcessBuilder` without shell interpolation or `java.desktop` / MC version-specific `Util` coupling.
         */
        fun openDefaultSystemBrowser(authorizationUrl: String): Boolean {
            return runCatching {
                val uri = URI.create(authorizationUrl)
                val scheme = uri.scheme?.lowercase().orEmpty()
                require(scheme == "http" || scheme == "https") { "Unsupported URI scheme: $scheme" }
                val safeUrl = uri.toASCIIString()
                val os = System.getProperty("os.name").orEmpty().lowercase()
                val cmd = when {
                    os.contains("win") -> listOf("rundll32", "url.dll,FileProtocolHandler", safeUrl)
                    os.contains("mac") -> listOf("open", safeUrl)
                    else -> listOf("xdg-open", safeUrl)
                }
                ProcessBuilder(cmd).redirectErrorStream(true).start()
                true
            }.getOrDefault(false)
        }
    }
}
