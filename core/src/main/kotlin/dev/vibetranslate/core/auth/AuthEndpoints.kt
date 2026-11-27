package dev.vibetranslate.core.auth

import kotlinx.serialization.Serializable

@Serializable
enum class AuthProviderId {
    TOKENDANCE,
    OPENROUTER,
}

enum class TokenExchangeStyle {
    OAUTH2_FORM_PKCE,
    OPENROUTER_JSON_PKCE,
    TOKENDANCE_JSON_PKCE,
}

data class OAuthEndpointConfig(
    val providerId: AuthProviderId,
    val displayName: String,
    val authorizationUrl: String,
    val tokenUrl: String,
    val clientId: String?,
    val scopes: List<String> = emptyList(),
    val exchangeStyle: TokenExchangeStyle = TokenExchangeStyle.OAUTH2_FORM_PKCE,
    val appUrl: String? = null,
    val keyName: String? = null,
) {
    val isConfigured: Boolean
        get() = !authorizationUrl.startsWith("TODO_") &&
            !tokenUrl.startsWith("TODO_") &&
            (
                exchangeStyle == TokenExchangeStyle.OPENROUTER_JSON_PKCE ||
                    exchangeStyle == TokenExchangeStyle.TOKENDANCE_JSON_PKCE ||
                    (!clientId.isNullOrBlank() && !clientId.startsWith("TODO_"))
                )
}

/**
 * Centralized OAuth 2.0 + S256 PKCE and gateway endpoint registry.
 *
 * IMPORTANT (Iron Rule #4): Never hardcode secrets here. Both TokenDance and OpenRouter support
 * official keyless client S256 PKCE API Key authorization without a static client_secret.
 */
object AuthEndpoints {
    const val TOKENDANCE_APP_URL = "app://vibetranslate"
    const val TOKENDANCE_KEY_NAME = "Vibe Translate"
    const val TOKENDANCE_SYSTEM_ONE_URL = "https://tokendance.space/gateway/typesafe/v1/systemone"
    const val TOKENDANCE_JEV_PRIMARY_MODEL = "ateve-jev-v1"
    const val TOKENDANCE_JEV_FALLBACK_MODEL = "bocha-jev-v1"
    const val TOKENDANCE_JEV_MODEL = TOKENDANCE_JEV_PRIMARY_MODEL
    val TOKENDANCE_JEV_MODELS = listOf(TOKENDANCE_JEV_PRIMARY_MODEL, TOKENDANCE_JEV_FALLBACK_MODEL)
    const val TOKENDANCE_CHAT_COMPLETIONS_URL = "https://tokendance.space/gateway/v1/chat/completions"

    const val OPENROUTER_CHAT_COMPLETIONS_URL = "https://openrouter.ai/api/v1/chat/completions"

    // Official TokenDance keyless API Key OAuth + S256 PKCE (https://tokendance.space/docs/api-key-oauth.md)
    // Powers System 1 (`bocha-jev-v1`) structured decisions without billing paid LLM text translations.
    val TOKENDANCE_OAUTH = OAuthEndpointConfig(
        providerId = AuthProviderId.TOKENDANCE,
        displayName = "TokenDance",
        authorizationUrl = "https://tokendance.space/auth",
        tokenUrl = "https://tokendance.space/portal/api/v1/auth/keys",
        clientId = null,
        scopes = emptyList(),
        exchangeStyle = TokenExchangeStyle.TOKENDANCE_JSON_PKCE,
        appUrl = TOKENDANCE_APP_URL,
        keyName = TOKENDANCE_KEY_NAME,
    )

    // OpenRouter publicly documents keyless client PKCE exchange via /auth and /api/v1/auth/keys
    val OPENROUTER_OAUTH = OAuthEndpointConfig(
        providerId = AuthProviderId.OPENROUTER,
        displayName = "OpenRouter",
        authorizationUrl = "https://openrouter.ai/auth",
        tokenUrl = "https://openrouter.ai/api/v1/auth/keys",
        clientId = null,
        scopes = emptyList(),
        exchangeStyle = TokenExchangeStyle.OPENROUTER_JSON_PKCE,
    )

    fun defaultConfigFor(providerId: AuthProviderId): OAuthEndpointConfig = when (providerId) {
        AuthProviderId.TOKENDANCE -> TOKENDANCE_OAUTH
        AuthProviderId.OPENROUTER -> OPENROUTER_OAUTH
    }
}
