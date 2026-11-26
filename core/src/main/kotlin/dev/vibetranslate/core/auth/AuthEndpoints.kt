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
}

data class OAuthEndpointConfig(
    val providerId: AuthProviderId,
    val displayName: String,
    val authorizationUrl: String,
    val tokenUrl: String,
    val clientId: String?,
    val scopes: List<String> = emptyList(),
    val exchangeStyle: TokenExchangeStyle = TokenExchangeStyle.OAUTH2_FORM_PKCE,
) {
    val isConfigured: Boolean
        get() = !authorizationUrl.startsWith("TODO_") &&
            !tokenUrl.startsWith("TODO_") &&
            (exchangeStyle == TokenExchangeStyle.OPENROUTER_JSON_PKCE || (!clientId.isNullOrBlank() && !clientId.startsWith("TODO_")))
}

/**
 * Centralized OAuth 2.0 + S256 PKCE and gateway endpoint registry.
 *
 * IMPORTANT (Iron Rule #4): Never hardcode secrets here. Unconfirmed third-party client_ids
 * or OAuth paths MUST remain explicitly marked with `TODO_` until verified in the developer console.
 */
object AuthEndpoints {
    const val TOKENDANCE_SYSTEM_ONE_URL = "https://tokendance.space/gateway/typesafe/v1/systemone"
    const val TOKENDANCE_JEV_MODEL = "bocha-jev-v1"
    const val TOKENDANCE_CHAT_COMPLETIONS_URL = "https://tokendance.space/v1/chat/completions"

    const val OPENROUTER_CHAT_COMPLETIONS_URL = "https://openrouter.ai/api/v1/chat/completions"

    // TODO(tokendance-oauth): Fill in exact public Client ID and Authorize/Token URLs from TokenDance developer console.
    val TOKENDANCE_OAUTH = OAuthEndpointConfig(
        providerId = AuthProviderId.TOKENDANCE,
        displayName = "TokenDance",
        authorizationUrl = "TODO_TOKENDANCE_OAUTH_AUTHORIZE_URL",
        tokenUrl = "TODO_TOKENDANCE_OAUTH_TOKEN_URL",
        clientId = "TODO_TOKENDANCE_PUBLIC_CLIENT_ID",
        scopes = listOf("inference", "systemone"),
        exchangeStyle = TokenExchangeStyle.OAUTH2_FORM_PKCE,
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
