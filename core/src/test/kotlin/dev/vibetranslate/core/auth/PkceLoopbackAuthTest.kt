package dev.vibetranslate.core.auth

import com.sun.net.httpserver.HttpServer
import dev.vibetranslate.core.net.HttpRequestSpec
import dev.vibetranslate.core.net.JdkHttpClientTransport
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PkceLoopbackAuthTest {

    @Test
    fun `pkce s256 challenge matches RFC 7636 Appendix B test vector`() {
        val rfcVerifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val expectedChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        assertEquals(expectedChallenge, PkceCodec.computeS256Challenge(rfcVerifier))
    }

    @Test
    fun `official tokendance and openrouter keyless PKCE endpoints are configured and TODO guards fail fast`(
        @TempDir tempDir: Path,
    ) = runBlocking {
        assertTrue(AuthEndpoints.TOKENDANCE_OAUTH.isConfigured)
        assertTrue(AuthEndpoints.OPENROUTER_OAUTH.isConfigured)
        assertEquals("https://tokendance.space/auth", AuthEndpoints.TOKENDANCE_OAUTH.authorizationUrl)
        assertEquals("https://tokendance.space/portal/api/v1/auth/keys", AuthEndpoints.TOKENDANCE_OAUTH.tokenUrl)
        assertEquals("app://vibetranslate", AuthEndpoints.TOKENDANCE_OAUTH.appUrl)
        assertEquals("https://tokendance.space/gateway/v1/chat/completions", AuthEndpoints.TOKENDANCE_CHAT_COMPLETIONS_URL)

        val unconfiguredCustom = OAuthEndpointConfig(
            providerId = AuthProviderId.TOKENDANCE,
            displayName = "Unconfigured Provider",
            authorizationUrl = "TODO_AUTHORIZE_URL",
            tokenUrl = "TODO_TOKEN_URL",
            clientId = "TODO_CLIENT_ID",
            exchangeStyle = TokenExchangeStyle.OAUTH2_FORM_PKCE,
        )
        assertFalse(unconfiguredCustom.isConfigured)

        val store = CredentialStore(tempDir)
        val authenticator = LoopbackPkceAuthenticator(JdkHttpClientTransport(), store)
        var browserOpened = false
        val outcome = authenticator.authenticate(unconfiguredCustom) {
            browserOpened = true
        }
        assertFalse(browserOpened)
        assertTrue(outcome is LoopbackPkceAuthenticator.AuthOutcome.EndpointNotConfigured)
    }

    @Test
    fun `tokendance keyless JSON PKCE loopback flow sends app_url and key_name and exchanges code for key`(
        @TempDir tempDir: Path,
    ) = runBlocking {
        var capturedChallengeAtAuthorize = ""
        val mockTokenDanceServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val providerPort = mockTokenDanceServer.address.port

        mockTokenDanceServer.createContext("/portal/api/v1/auth/keys") { exchange ->
            val jsonBody = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
            val codeMatch = Regex(""""code"\s*:\s*"([^"]+)"""").find(jsonBody)?.groupValues?.get(1)
            val verifierMatch = Regex(""""code_verifier"\s*:\s*"([^"]+)"""").find(jsonBody)?.groupValues?.get(1)
            val methodMatch = Regex(""""code_challenge_method"\s*:\s*"([^"]+)"""").find(jsonBody)?.groupValues?.get(1)

            val recomputed = verifierMatch?.let { PkceCodec.computeS256Challenge(it) }
            if (codeMatch == "td_code_888" && methodMatch == "S256" && recomputed == capturedChallengeAtAuthorize) {
                val resp = """{"key":"td_sk_live_user_key_999"}"""
                val bytes = resp.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            } else {
                exchange.sendResponseHeaders(403, 0)
                exchange.responseBody.close()
            }
        }
        mockTokenDanceServer.start()

        try {
            val transport = JdkHttpClientTransport()
            val store = CredentialStore(tempDir)
            val authenticator = LoopbackPkceAuthenticator(transport, store, ttlMillis = 10_000L)
            val mockTdConfig = AuthEndpoints.TOKENDANCE_OAUTH.copy(
                authorizationUrl = "http://127.0.0.1:$providerPort/auth",
                tokenUrl = "http://127.0.0.1:$providerPort/portal/api/v1/auth/keys",
            )

            val scope = CoroutineScope(Dispatchers.IO)
            val outcome = authenticator.authenticate(mockTdConfig) { authUrl ->
                val uri = URI.create(authUrl)
                val query = uri.rawQuery.split('&').associate { kv ->
                    val idx = kv.indexOf('=')
                    URLDecoder.decode(kv.substring(0, idx), Charsets.UTF_8) to
                        URLDecoder.decode(kv.substring(idx + 1), Charsets.UTF_8)
                }
                assertEquals("S256", query["code_challenge_method"])
                assertEquals("app://vibetranslate", query["app_url"])
                assertEquals("Vibe Translate", query["key_name"])
                capturedChallengeAtAuthorize = query["code_challenge"]!!
                val callbackUrl = query["callback_url"]!!
                assertTrue(callbackUrl.contains("state="))

                // TokenDance preserves existing query params on callback_url and appends &code=<CODE>
                scope.launch {
                    val callbackResp = transport.execute(
                        HttpRequestSpec(method = "GET", url = "$callbackUrl&code=td_code_888"),
                    )
                    assertEquals(200, callbackResp.statusCode)
                }
            }

            assertTrue(outcome is LoopbackPkceAuthenticator.AuthOutcome.Success)
            assertEquals("td_sk_live_user_key_999", store.getValidToken(AuthProviderId.TOKENDANCE))
        } finally {
            mockTokenDanceServer.stop(0)
        }
    }

    @Test
    fun `loopback pkce authenticator completes full S256 authorization code exchange and persists token`(
        @TempDir tempDir: Path,
    ) = runBlocking {
        var capturedChallengeAtAuthorize = ""
        val mockAuthProviderServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val providerPort = mockAuthProviderServer.address.port

        mockAuthProviderServer.createContext("/oauth/token") { exchange ->
            val formBody = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
            val params = formBody.split('&').associate { kv ->
                val idx = kv.indexOf('=')
                URLDecoder.decode(kv.substring(0, idx), Charsets.UTF_8) to
                    URLDecoder.decode(kv.substring(idx + 1), Charsets.UTF_8)
            }
            val verifier = params["code_verifier"].orEmpty()
            // Verify S256 PKCE proof on mock server!
            val recomputed = PkceCodec.computeS256Challenge(verifier)
            if (params["code"] == "valid_auth_code_123" && recomputed == capturedChallengeAtAuthorize) {
                val json = """{"access_token":"td_live_user_token_xyz","expires_in":3600}"""
                val bytes = json.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            } else {
                exchange.sendResponseHeaders(400, 0)
                exchange.responseBody.close()
            }
        }
        mockAuthProviderServer.start()

        try {
            val transport = JdkHttpClientTransport()
            val store = CredentialStore(tempDir)
            val authenticator = LoopbackPkceAuthenticator(transport, store, ttlMillis = 10_000L)
            val customEndpoint = OAuthEndpointConfig(
                providerId = AuthProviderId.TOKENDANCE,
                displayName = "TokenDance Local Mock",
                authorizationUrl = "http://127.0.0.1:$providerPort/oauth/authorize",
                tokenUrl = "http://127.0.0.1:$providerPort/oauth/token",
                clientId = "vibe_translate_public_client",
                scopes = listOf("inference", "systemone"),
                exchangeStyle = TokenExchangeStyle.OAUTH2_FORM_PKCE,
            )

            val scope = CoroutineScope(Dispatchers.IO)
            val outcome = authenticator.authenticate(customEndpoint) { authUrl ->
                val uri = URI.create(authUrl)
                val query = uri.rawQuery.split('&').associate { kv ->
                    val idx = kv.indexOf('=')
                    URLDecoder.decode(kv.substring(0, idx), Charsets.UTF_8) to
                        URLDecoder.decode(kv.substring(idx + 1), Charsets.UTF_8)
                }
                assertEquals("S256", query["code_challenge_method"])
                capturedChallengeAtAuthorize = query["code_challenge"]!!
                val redirectUri = query["redirect_uri"]!!
                val state = query["state"]!!

                // Simulate user browser redirecting back to the local PKCE loopback server
                scope.launch {
                    val callbackResp = transport.execute(
                        HttpRequestSpec(
                            method = "GET",
                            url = "$redirectUri?code=valid_auth_code_123&state=$state",
                        ),
                    )
                    assertEquals(200, callbackResp.statusCode)
                    assertTrue(callbackResp.body.contains("Vibe Translate Connected"))
                }
            }

            assertTrue(outcome is LoopbackPkceAuthenticator.AuthOutcome.Success)
            assertEquals("td_live_user_token_xyz", store.getValidToken(AuthProviderId.TOKENDANCE))

            // Reload from disk to verify persistence
            val reloadedStore = CredentialStore(tempDir)
            assertEquals("td_live_user_token_xyz", reloadedStore.getValidToken(AuthProviderId.TOKENDANCE))
        } finally {
            mockAuthProviderServer.stop(0)
        }
    }
}
