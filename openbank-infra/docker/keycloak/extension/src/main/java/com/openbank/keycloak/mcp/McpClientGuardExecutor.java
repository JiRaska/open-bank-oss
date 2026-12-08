// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.keycloak.mcp;

import org.jboss.logging.Logger;
import org.keycloak.OAuthErrorException;
import org.keycloak.jose.jws.JWSInput;
import org.keycloak.models.ClientModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.protocol.oidc.par.clientpolicy.context.PushedAuthorizationRequestContext;
import org.keycloak.representations.JsonWebToken;
import org.keycloak.representations.idm.ClientPolicyExecutorConfigurationRepresentation;
import org.keycloak.services.clientpolicy.ClientPolicyContext;
import org.keycloak.services.clientpolicy.ClientPolicyException;
import org.keycloak.services.clientpolicy.context.AuthorizationRequestContext;
import org.keycloak.services.clientpolicy.context.TokenExchangeRequestContext;
import org.keycloak.services.clientpolicy.context.TokenRefreshResponseContext;
import org.keycloak.services.clientpolicy.context.TokenResponseContext;
import org.keycloak.services.clientpolicy.executor.ClientPolicyExecutorProvider;
import org.keycloak.sessions.AuthenticationSessionModel;

import java.time.Instant;
import java.util.List;

import static org.keycloak.protocol.oidc.par.endpoints.ParEndpoint.PAR_DPOP_PROOF_JKT;

/**
 * Realm client-policy executor for every client carrying {@code openbank.mcp.tier}. It is bound by
 * an {@code any-client} condition and is a no-op for every other client.
 *
 * <ul>
 *   <li>#16667 / ADR-0385 D1: refuses token exchange — legacy v1 and standard v2 alike, both of
 *       which raise {@code TOKEN_EXCHANGE_REQUEST} from the token-exchange grant — when the
 *       requesting client is an MCP client, and when the subject token was issued to one. An MCP
 *       access token can therefore never mint a refresh chain outside its rotated family.</li>
 *   <li>ADR-0385 D1 / D7.4 (RFC 8707): at PAR, a {@code resource} that is absent or other than
 *       the one the client is bound to is {@code invalid_target}. Keycloak 26.8.1 does not enforce
 *       it itself (#16665).</li>
 *   <li>ADR-0385 D2 / #16665: {@code prompt=create} (registration) is {@code invalid_request} at
 *       PAR and at the authorization request, so an MCP client never reaches a registration form
 *       whatever the realm's registration setting.</li>
 *   <li>ADR-0385 D3: at the authorization request, records the PAR-held request facts the
 *       withheld-code authenticator recomputes the connect context from. They are written here,
 *       server-side, so nothing the browser sends later can change them.</li>
 * </ul>
 */
public class McpClientGuardExecutor implements ClientPolicyExecutorProvider<ClientPolicyExecutorConfigurationRepresentation> {
    private static final Logger LOG = Logger.getLogger(McpClientGuardExecutor.class);

    private final KeycloakSession session;

    public McpClientGuardExecutor(KeycloakSession session) {
        this.session = session;
    }

    @Override
    public String getProviderId() {
        return McpClientGuardExecutorFactory.PROVIDER_ID;
    }

    @Override
    public void executeOnEvent(ClientPolicyContext context) throws ClientPolicyException {
        switch (context.getEvent()) {
            case TOKEN_EXCHANGE_REQUEST -> refuseExchange((TokenExchangeRequestContext) context);
            case PUSHED_AUTHORIZATION_REQUEST -> checkResource((PushedAuthorizationRequestContext) context);
            case AUTHORIZATION_REQUEST -> recordRequest((AuthorizationRequestContext) context);
            case TOKEN_RESPONSE -> McpConnectTokenPolicy.authorizationCode(session, (TokenResponseContext) context);
            case TOKEN_REFRESH_RESPONSE -> McpConnectTokenPolicy.refresh(session, (TokenRefreshResponseContext) context);
            default -> {
                // not an MCP-relevant event
            }
        }
    }

    static boolean isMcp(ClientModel client) {
        return client != null && (McpConnectPolicy.isMcpClient(client.getAttribute(McpConnectPolicy.TIER_ATTRIBUTE))
                || McpConnectPolicy.bankAdapterReserved(client));
    }

    private void refuseExchange(TokenExchangeRequestContext context) throws ClientPolicyException {
        ClientModel requester = context.getClient();
        if (isMcp(requester)) {
            LOG.warnf("refused token exchange requested by MCP client %s", requester.getClientId());
            throw new ClientPolicyException(OAuthErrorException.UNAUTHORIZED_CLIENT,
                    "token exchange is not available to MCP clients");
        }
        // Whoever asks: no exchange may mint a token FOR the MCP resource / audience. MCP tokens
        // come from the connect flow (fresh passkey + SCA) and nowhere else.
        var params = context.getTokenExchangeContext().getParams();
        java.util.Set<String> targets = mcpTargets();
        if (McpConnectPolicy.targetsAny(params.getAudience(), targets)
                || McpConnectPolicy.targetsAny(params.getResource(), targets)) {
            LOG.warnf("refused token exchange targeting the MCP resource, requested by %s",
                    requester == null ? "?" : requester.getClientId());
            throw new ClientPolicyException(OAuthErrorException.INVALID_TARGET,
                    "a token for the MCP resource cannot be obtained by exchange");
        }
        String subjectToken = params.getSubjectToken();
        String issuedFor = issuedFor(subjectToken);
        if (issuedFor != null && isMcp(session.getContext().getRealm().getClientByClientId(issuedFor))) {
            LOG.warnf("refused token exchange of a token issued to MCP client %s", issuedFor);
            throw new ClientPolicyException(OAuthErrorException.INVALID_REQUEST,
                    "a token issued to an MCP client cannot be exchanged");
        }
    }

    /**
     * Every MCP client id, its bound resource, and every audience its audience mapper adds — so an
     * exchange asking for audience=<an MCP client> (v1 audience = target client id) is refused too.
     */
    private java.util.Set<String> mcpTargets() {
        java.util.Set<String> out = new java.util.HashSet<>();
        session.getContext().getRealm().getClientsStream().filter(McpClientGuardExecutor::isMcp).forEach(c -> {
            out.add(c.getClientId());
            String r = c.getAttribute(McpConnectPolicy.RESOURCE_ATTRIBUTE);
            if (r != null && !r.isBlank()) {
                out.add(r);
            }
            c.getProtocolMappersStream()
                    .filter(m -> "oidc-audience-mapper".equals(m.getProtocolMapper()))
                    .map(m -> m.getConfig() == null ? null : m.getConfig().get("included.custom.audience"))
                    .filter(v -> v != null && !v.isBlank())
                    .forEach(out::add);
        });
        return out;
    }

    /** The unverified {@code azp}, used only to REFUSE more; Keycloak verifies the token itself. */
    private static String issuedFor(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        try {
            return new JWSInput(token).readJsonContent(JsonWebToken.class).getIssuedFor();
        } catch (Exception e) {
            return null;
        }
    }

    private void checkResource(PushedAuthorizationRequestContext context) throws ClientPolicyException {
        ClientModel client = context.getClient();
        if (!isMcp(client)) {
            return;
        }
        if (context.getRequestParameters() != null
                && context.getRequestParameters().containsKey(PAR_DPOP_PROOF_JKT)) {
            throw new ClientPolicyException(OAuthErrorException.INVALID_REQUEST, "reserved PAR parameter");
        }
        var parameters = context.getRequestParameters();
        var scopes = parameters == null ? null : parameters.get("scope");
        if (scopes != null && (scopes.size() != 1
                || !McpConnectPolicy.paymentProposalScopeAllowed(client, scopes.getFirst()))) {
            throw new ClientPolicyException(OAuthErrorException.INVALID_SCOPE, "MCP scope is not available");
        }
        String normalized = McpConnectContext.canonicalScopes(scopes == null ? null : scopes.getFirst());
        if (List.of(normalized.split(" ")).contains(McpConnectAuthorityClient.HOSTED_READ_SCOPE)
                && (!McpHostedRefreshGrantFactory.enabled() || !McpConnectPolicy.bankAdapterAllowed(client)
                || !(McpConnectAuthorityClient.HOSTED_READ_SCOPE + " openid").equals(normalized))) {
            throw new ClientPolicyException("invalid_scope", "hosted balance consent scope is unavailable");
        }
        var prompts = parameters == null ? null : parameters.get("prompt");
        if (prompts != null && prompts.stream().anyMatch(McpConnectPolicy::promptRequestsRegistration)) {
            throw new ClientPolicyException(OAuthErrorException.INVALID_REQUEST, "registration is not available to MCP clients");
        }
        List<String> requested = parameters == null ? null : parameters.get("resource");
        if (!McpConnectPolicy.resourceAllowed(requested, client.getAttribute(McpConnectPolicy.RESOURCE_ATTRIBUTE))) {
            throw new ClientPolicyException("invalid_target", "resource is not the one this client is bound to");
        }
    }

    private void recordRequest(AuthorizationRequestContext context) throws ClientPolicyException {
        ClientModel client = context.getClient();
        if (!isMcp(client)) {
            return;
        }
        String requestUri = context.getRequestParameters() == null ? null
                : context.getRequestParameters().getFirst("request_uri");
        if (!context.isParRequest() || requestUri == null) {
            throw new ClientPolicyException(OAuthErrorException.INVALID_REQUEST, "MCP clients must use PAR");
        }
        try {
            McpConnectContext.parRequestId(requestUri);
        } catch (IllegalArgumentException e) {
            throw new ClientPolicyException(OAuthErrorException.INVALID_REQUEST, "malformed request_uri");
        }
        if (McpConnectPolicy.promptRequestsRegistration(context.getAuthorizationEndpointRequest().getPrompt())) {
            throw new ClientPolicyException(OAuthErrorException.INVALID_REQUEST, "registration is not available to MCP clients");
        }
        String resource = client.getAttribute(McpConnectPolicy.RESOURCE_ATTRIBUTE);
        if (resource == null || resource.isBlank()) {
            throw new ClientPolicyException(OAuthErrorException.INVALID_REQUEST, "MCP client has no bound resource");
        }
        AuthenticationSessionModel auth = context.getAuthenticationSession();
        auth.setAuthNote(McpNotes.STARTED_AT, Long.toString(Instant.now().getEpochSecond()));
        auth.setAuthNote(McpNotes.REQUEST_URI, requestUri);
        auth.setAuthNote(McpNotes.REDIRECT_URI, context.getRedirectUri());
        String scope = context.getAuthorizationEndpointRequest().getScope();
        if (!McpConnectPolicy.paymentProposalScopeAllowed(client, scope)) {
            throw new ClientPolicyException(OAuthErrorException.INVALID_SCOPE, "MCP scope is not available");
        }
        auth.setAuthNote(McpNotes.SCOPE, scope);
        auth.setAuthNote(McpNotes.RESOURCE, resource);
        // Keycloak makes the verified PAR proof available before this authorization callback.
        // The request's optional dpop_jkt parameter is not evidence of possession.
        var authorization = context.getAuthorizationEndpointRequest();
        if ("S256".equals(authorization.getCodeChallengeMethod()) && authorization.getCodeChallenge() != null) {
            auth.setAuthNote(McpNotes.PKCE_CHALLENGE, authorization.getCodeChallenge());
        } else {
            auth.removeAuthNote(McpNotes.PKCE_CHALLENGE);
        }
        String parProof = session.getAttribute(PAR_DPOP_PROOF_JKT, String.class);
        if (McpConnectPolicy.bankAdapterReserved(client)
                && (!McpConnectPolicy.bankAdapterAllowed(client) || parProof == null)) {
            throw new ClientPolicyException(OAuthErrorException.INVALID_REQUEST,
                    "bank adapter requires verified PAR proof");
        }
        if (parProof == null) {
            auth.removeAuthNote(McpNotes.PAR_PROOF_JKT);
        } else {
            auth.setAuthNote(McpNotes.PAR_PROOF_JKT, parProof);
        }
    }
}
