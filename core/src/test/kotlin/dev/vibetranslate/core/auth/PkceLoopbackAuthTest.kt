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
    fun `unconfigured TODO tokendance endpoint fails fast cleanly without opening network sockets`(
        @TempDir tempDir: Path,
    ) = runBlocking {
        assertFalse(AuthEndpoints.TOKENDANCE_OAUTH.isConfigured)
        assertTrue(AuthEndpoints.OPENROUTER_OAUTH.isConfigured)

        val store = CredentialStore(tempDir)
        val authenticator = LoopbackPkceAuthenticator(JdkHttpClientTransport(), store)
        var browserOpened = false
        val outcome = authenticator.authenticate(AuthEndpoints.TOKENDANCE_OAUTH) {
            browserOpened = true
        }
        assertFalse(browserOpened)
        assertTrue(outcome is LoopbackPkceAuthenticator.AuthOutcome.EndpointNotConfigured)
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
