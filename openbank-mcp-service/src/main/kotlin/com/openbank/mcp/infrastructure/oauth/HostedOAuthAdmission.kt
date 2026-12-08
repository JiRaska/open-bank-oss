// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.oauth

import com.openbank.mcp.infrastructure.oauth.HostedOAuthStart.Companion.MAX_VENDOR_STATE_LENGTH
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

/**
 * Fail-closed public OAuth request policy for the bank facade. Bank-side admission is separate
 * and still requires authenticated PAR, S256 and DPoP. Transport must reject duplicate form
 * parameters before constructing an authorization request.
 */
internal object HostedOAuthAdmission {
    const val RESOURCE = "https://mcp.open-bank.tech/customer/hosted-mcp"
    const val BANK_RESOURCE = "https://mcp.open-bank.tech/customer/mcp"
    const val RESOURCE_PATH = "/customer/hosted-mcp"
    const val METADATA_PATH = "/.well-known/oauth-protected-resource/customer/hosted-mcp"
    const val METADATA_URL = "https://mcp.open-bank.tech$METADATA_PATH"
    const val BANK_CALLBACK = "https://mcp.open-bank.tech/oauth/hosted/callback"
    const val OUTER_SCOPE = "mcp:balance:read"
    const val BANK_SCOPE = "openid"
    const val PROPOSAL_SCOPE = "mcp:payment:propose"

    enum class Scope(val wire: String, val bankScope: String, val durationScope: String, val lifecycle: String) {
        BALANCE(OUTER_SCOPE, BANK_SCOPE, "mcp:hosted:read:90d", "hosted_read_90d"),
        BALANCE_AND_PROPOSAL(
            "$OUTER_SCOPE $PROPOSAL_SCOPE",
            "$BANK_SCOPE $PROPOSAL_SCOPE",
            "mcp:hosted:read-propose:90d",
            "hosted_read_propose_90d",
        ),
        ;

        companion object {
            fun requested(value: String?): Scope? = when (value) {
                OUTER_SCOPE -> BALANCE
                BALANCE_AND_PROPOSAL.wire, "$PROPOSAL_SCOPE $OUTER_SCOPE" -> BALANCE_AND_PROPOSAL
                else -> null
            }

            fun stored(value: String): Scope? = entries.singleOrNull { it.wire == value }
        }
    }

    fun supportedScopes(proposalsEnabled: Boolean): List<String> =
        if (proposalsEnabled) listOf(OUTER_SCOPE, PROPOSAL_SCOPE) else listOf(OUTER_SCOPE)

    private val s256Challenge = Regex("[A-Za-z0-9_-]{43}")
    private val pkceVerifier = Regex("[A-Za-z0-9._~-]{43,128}")

    enum class TokenAuthentication {
        PRIVATE_KEY_JWT,
        CLIENT_SECRET_BASIC,
        CLIENT_SECRET_POST,
    }

    enum class Vendor(
        val clientId: String,
        val callback: String,
        val bankClientId: String,
        val tokenAuthentication: Set<TokenAuthentication>,
    ) {
        CHATGPT(
            "https://chatgpt.com/oauth/client.json",
            "https://chatgpt.com/connector_platform_oauth_redirect",
            "mcp-bank-hosted-chatgpt",
            setOf(TokenAuthentication.PRIVATE_KEY_JWT),
        ),
        CLAUDE(
            "mcp-claude-sandbox",
            "https://claude.ai/api/mcp/auth_callback",
            "mcp-bank-hosted-claude",
            setOf(TokenAuthentication.CLIENT_SECRET_BASIC, TokenAuthentication.CLIENT_SECRET_POST),
        ),
    }

    // Use ordinary classes so accidental string interpolation cannot print state or PKCE material.
    class AuthorizationRequest(
        val clientId: String?,
        val redirectUri: String?,
        val responseType: String?,
        val codeChallenge: String?,
        val codeChallengeMethod: String?,
        val state: String?,
        val scope: String?,
        val resource: String?,
    )

    class Registration(val vendor: Vendor, val clientId: String, val callback: String)

    class Registrations(private val scopedChatGpt: Registration? = null) {
        init {
            if (scopedChatGpt != null) {
                require(scopedChatGpt.vendor == Vendor.CHATGPT && scopedChatGpt.clientId != Vendor.CHATGPT.clientId)
                require(isExactChatGptUri(scopedChatGpt.clientId) && isExactChatGptUri(scopedChatGpt.callback))
            }
        }

        fun find(clientId: String?): Registration? {
            if (clientId != null && scopedChatGpt?.clientId == clientId) return scopedChatGpt
            return Vendor.entries.singleOrNull {
                it.clientId == clientId
            }?.let { Registration(it, it.clientId, it.callback) }
        }

        private fun isExactChatGptUri(value: String): Boolean {
            val uri = URI.create(value)
            val approvedOrigin = uri.scheme == "https" && uri.rawAuthority == "chatgpt.com"
            val cleanPath = !uri.rawPath.isNullOrBlank() && '*' !in value && uri.normalize() == uri
            val cleanSuffix = uri.rawQuery == null && uri.rawFragment == null
            return approvedOrigin && cleanPath && cleanSuffix
        }
    }

    class Authorization internal constructor(
        val registration: Registration,
        val state: String,
        val challenge: String,
        val scope: Scope,
    ) {
        val vendor get() = registration.vendor
    }

    fun admit(
        request: AuthorizationRequest,
        enabled: Set<Vendor> = emptySet(),
        registrations: Registrations = Registrations(),
        proposalsEnabled: Boolean = false,
    ): Authorization? {
        val registration = registrations.find(request.clientId) ?: return null
        if (registration.vendor !in enabled || registration.callback != request.redirectUri) return null
        val state = request.state?.takeIf { it.length in 1..MAX_VENDOR_STATE_LENGTH && it.all { c -> c in '!'..'~' } }
            ?: return null
        val challenge = request.codeChallenge?.takeIf(s256Challenge::matches) ?: return null
        val challengeBytes = Base64.getUrlDecoder().decode(challenge)
        val canonicalChallenge = Base64.getUrlEncoder().withoutPadding().encodeToString(challengeBytes)
        if (canonicalChallenge != challenge) return null
        if (request.responseType != "code" || request.codeChallengeMethod != "S256") return null
        if (request.resource != RESOURCE) return null
        val scope = Scope.requested(request.scope) ?: return null
        if (scope == Scope.BALANCE_AND_PROPOSAL && !proposalsEnabled) return null
        return Authorization(registration, state, challenge, scope)
    }

    /**
     * [authenticatedVendor] must be derived by the token endpoint's verified client authenticator.
     * A caller-supplied client_id is not an authenticated identity.
     */
    fun matchesExchange(
        authorization: Authorization,
        authenticatedVendor: Vendor,
        redirectUri: String?,
        resource: String?,
        verifier: String?,
        authenticatedClientId: String = authenticatedVendor.clientId,
    ): Boolean {
        if (authorization.vendor != authenticatedVendor ||
            authorization.registration.clientId != authenticatedClientId
        ) {
            return false
        }
        if (redirectUri != authorization.registration.callback) return false
        if (resource != RESOURCE || verifier == null || !pkceVerifier.matches(verifier)) return false
        val hash = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(StandardCharsets.US_ASCII))
        return MessageDigest.isEqual(Base64.getUrlDecoder().decode(authorization.challenge), hash)
    }
}
