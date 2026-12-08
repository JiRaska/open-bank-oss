// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.keycloak.mcp;

import jakarta.ws.rs.core.Response;
import org.keycloak.OAuth2Constants;
import org.keycloak.events.EventType;
import org.keycloak.models.Constants;
import org.keycloak.protocol.oidc.grants.OAuth2GrantType;
import org.keycloak.representations.AccessToken;
import org.keycloak.representations.RefreshToken;
import org.keycloak.representations.dpop.DPoP;
import org.keycloak.services.CorsErrorResponseException;
import org.keycloak.services.Urls;
import org.keycloak.services.clientpolicy.ClientPolicyException;
import org.keycloak.services.util.DPoPUtil;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class McpHostedRefreshGrant implements OAuth2GrantType {
    static final String GRANT_TYPE = "urn:openbank:oauth:grant-type:hosted-mcp-refresh";
    static final String REFRESH_TYPE = "OpenBankHostedMcpRefresh";
    private static final String LIFECYCLE = "openbank_mcp_grant_lifecycle";
    private static final String ACTIVATED = "openbank_mcp_grant_activated_at";
    private static final String EXPIRES = "openbank_mcp_grant_expires_at";
    private static final String SECRET = "openbank_mcp_grant_refresh_secret";
    private static final String FAMILY = "openbank_mcp_grant_family";
    private static final String PARTY = "party_id";
    private static final String AUDIENCE = "openbank-mcp-service";
    private static final int ACCESS_SECONDS = 300;
    private static final String IDLE = "openbank_mcp_grant_idle_seconds";
    private static final SecureRandom RANDOM = new SecureRandom();

    static void activate(McpConnectAuthorityClient authority, McpConnectAuthorityClient.Stage stage,
                         McpConnectAuthorityClient.FamilyReference family, AccessToken access, RefreshToken refresh)
            throws IOException {
        String secret = newSecret();
        var binding = new McpConnectAuthorityClient.HostedRefreshBinding(access.getSubject(), digest(secret));
        var receipt = authority.activateHosted(stage, family, binding);
        long now = Instant.now().getEpochSecond();
        access.iat(now);
        refresh.iat(now);
        stampAccess(access, receipt, now);
        stampRefresh(refresh, receipt, secret, stage.request().partyId());
    }

    @Override
    public EventType getEventType() {
        return EventType.REFRESH_TOKEN;
    }

    @Override
    public Set<String> getTokenParameterNames() {
        return Set.of(OAuth2Constants.REFRESH_TOKEN);
    }

    @Override
    public boolean isConfidentialOnlyGrantType() {
        return true;
    }

    @Override
    public Response process(Context context) {
        if (!McpHostedRefreshGrantFactory.enabled()) {
            throw new CorsErrorResponseException(context.getCors(), "unsupported_grant_type",
                    "Hosted refresh is unavailable", Response.Status.BAD_REQUEST);
        }
        var session = context.getSession();
        var realm = context.getRealm();
        var client = context.getClient();
        if (client == null || !"openbank-customers".equals(realm.getName()) || !McpConnectPolicy.bankAdapterAllowed(client)) {
            throw deny(context);
        }
        var values = context.getFormParams().get(OAuth2Constants.REFRESH_TOKEN);
        if (values == null || values.size() != 1 || values.getFirst().isBlank() || values.getFirst().length() > 16384) {
            throw deny(context);
        }
        try {
            var proof = session.getAttribute(DPoPUtil.DPOP_SESSION_ATTRIBUTE, DPoP.class);
            RefreshToken refresh = session.tokens().decode(values.getFirst(), RefreshToken.class);
            String issuer = Urls.realmIssuer(session.getContext().getUri().getBaseUri(), realm.getName());
            long now = Instant.now().getEpochSecond();
            VerifiedGrant previous = verify(refresh, proof, issuer, client.getClientId(), now,
                    Math.max(realm.getNotBefore(), client.getNotBefore()));
            var user = session.users().getUserById(realm, refresh.getSubject());
            if (user == null || !user.isEnabled()
                    || !McpWithheldCodeAuthenticator.partyOf(user).filter(previous.party()::equals).isPresent()) {
                throw deny(context);
            }
            var factory = McpConnectTokenPolicy.factory(session);
            if (factory.allowsLegacyV1()) throw deny(context);
            String secret = newSecret();
            var receipt = factory.tokenAuthority().rotateHostedRefresh(previous.party(), client.getClientId(),
                    proof.getThumbprint(), previous.family(),
                    new McpConnectAuthorityClient.HostedRefreshBinding(refresh.getSubject(), previous.digest()), digest(secret),
                    previous.lifetime().profile());
            if (!previous.connection().equals(receipt.connectionId()) || !previous.lifetime().equals(receipt.lifetime())) {
                throw deny(context);
            }
            AccessToken access = new AccessToken();
            access.id(UUID.randomUUID().toString()).issuer(issuer).subject(refresh.getSubject())
                    .issuedFor(client.getClientId()).type(DPoPUtil.DPOP_TOKEN_TYPE);
            access.audience(AUDIENCE);
            access.iat(now);
            access.setConfirmation(refresh.getConfirmation());
            access.setOtherClaims(PARTY, previous.party());
            stampAccess(access, receipt, now);

            var rotated = new RefreshToken(access, refresh.getConfirmation(), null);
            rotated.id(UUID.randomUUID().toString());
            rotated.iat(now);
            stampRefresh(rotated, receipt, secret, previous.party());
            return context.getCors().add(Response.ok(Map.of(
                    "access_token", session.tokens().encode(access),
                    "refresh_token", session.tokens().encode(rotated),
                    "token_type", DPoPUtil.DPOP_TOKEN_TYPE,
                    "expires_in", access.getExp() - now,
                    "refresh_expires_in", rotated.getExp() - now,
                    "scope", receipt.lifetime().profile().scopes)).header("Cache-Control", "no-store").header("Pragma", "no-cache"));
        } catch (ClientPolicyException | IOException | IllegalArgumentException e) {
            throw deny(context);
        }
    }

    private record VerifiedGrant(String party, UUID connection, McpConnectAuthorityClient.FamilyReference family,
                                 McpConnectAuthorityClient.GrantLifetime lifetime, String digest) {
    }

    private static VerifiedGrant verify(RefreshToken token, DPoP proof, String issuer, String clientId, long now,
                                        int notBefore) throws IOException {
        if (token == null || proof == null || token.getConfirmation() == null
                || proof.getThumbprint() == null || !proof.getThumbprint().equals(token.getConfirmation().getKeyThumbprint())
                || !REFRESH_TYPE.equals(token.getType()) || !issuer.equals(token.getIssuer())
                || !clientId.equals(token.getIssuedFor())
                || token.getSubject() == null || token.getSubject().isBlank()
                || token.getIat() == null || token.getIat() > now || token.getIat() < notBefore || !token.isActive()) {
            throw new IOException("hosted refresh was not verified");
        }
        var claims = token.getOtherClaims();
        var profile = McpHostedConsentProfile.forScopes(token.getScope());
        if (profile == null || !profile.lifecycle.equals(claims.get(LIFECYCLE))) {
            throw new IOException("hosted refresh lifecycle is missing");
        }
        long activated = epoch(claims.get(ACTIVATED));
        long expires = epoch(claims.get(EXPIRES));
        long issue = token.getIat();
        Long idle = claims.containsKey(IDLE) ? epoch(claims.get(IDLE)) : null;
        if ((idle == null && profile != McpHostedConsentProfile.READ) ||
                (idle != null && idle != McpHostedConsentProfile.IDLE_SECONDS)) {
            throw new IOException("invalid hosted inactivity policy");
        }
        // Earlier read-only families retain their original immutable expiry and cannot gain proposals.
        long refreshDeadline = idle == null ? expires : Math.min(expires, issue + idle);
        if (activated > now || refreshDeadline <= now || !Long.valueOf(refreshDeadline).equals(token.getExp())
                || expires - activated != 7_776_000) {
            throw new IOException("hosted refresh lifetime is invalid");
        }
        String connection = claim(claims, McpConnectTokenPolicy.CONNECTION_CLAIM);
        UUID id = UUID.fromString(connection);
        if (!id.toString().equals(connection) || !connection.equals(token.getSessionId())) {
            throw new IOException("hosted refresh connection is invalid");
        }
        return new VerifiedGrant(claim(claims, PARTY), id,
                new McpConnectAuthorityClient.FamilyReference(claim(claims, FAMILY)),
                new McpConnectAuthorityClient.GrantLifetime(profile, activated, expires, idle), digest(claim(claims, SECRET)));
    }

    private static void stampAccess(AccessToken token, McpConnectAuthorityClient.Activation receipt, long now) throws IOException {
        long maxExpiry = Math.min(now + ACCESS_SECONDS, receipt.lifetime().expiresAt());
        long expiry = token.getExp() == null ? maxExpiry : Math.min(token.getExp(), maxExpiry);
        if (expiry <= now) throw new IOException("hosted consent is expired");
        token.exp(expiry);
        token.setScope(receipt.lifetime().profile().scopes);
        stampLifetime(token, receipt);
    }

    private static void stampRefresh(RefreshToken token, McpConnectAuthorityClient.Activation receipt, String secret, String party) {
        Long idle = receipt.lifetime().idleSeconds();
        long expires = receipt.lifetime().expiresAt();
        token.type(REFRESH_TYPE).exp(idle == null ? expires : Math.min(expires, token.getIat() + idle));
        token.setScope(receipt.lifetime().profile().scopes);
        token.getOtherClaims().remove(Constants.REUSE_ID);
        token.setOtherClaims(SECRET, secret);
        token.setOtherClaims(FAMILY, receipt.family().value());
        token.setOtherClaims(PARTY, party);
        stampLifetime(token, receipt);
    }

    private static void stampLifetime(AccessToken token, McpConnectAuthorityClient.Activation receipt) {
        token.setSessionId(receipt.connectionId().toString());
        McpConnectTokenPolicy.bindConnection(token, receipt.connectionId());
        token.setOtherClaims(LIFECYCLE, receipt.lifetime().profile().lifecycle);
        token.setOtherClaims(ACTIVATED, receipt.lifetime().activatedAt());
        token.setOtherClaims(EXPIRES, receipt.lifetime().expiresAt());
        if (receipt.lifetime().idleSeconds() != null) {
            token.setOtherClaims(IDLE, receipt.lifetime().idleSeconds());
        } else {
            token.getOtherClaims().remove(IDLE);
        }
    }

    private static String newSecret() {
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(random);
    }

    private static String digest(String secret) {
        McpConnectContextV2.requireCanonicalThumbprint(secret);
        return McpConnectContext.sha256Hex(Base64.getUrlDecoder().decode(secret));
    }

    private static String claim(Map<String, Object> claims, String name) throws IOException {
        if (claims.get(name) instanceof String value && !value.isBlank()) return value;
        throw new IOException("required hosted refresh claim is missing");
    }

    private static long epoch(Object value) throws IOException {
        if (value instanceof Integer epoch && epoch > 0) return epoch.longValue();
        if (value instanceof Long epoch && epoch > 0) return epoch;
        throw new IOException("hosted refresh timestamp is invalid");
    }

    private static CorsErrorResponseException deny(Context context) {
        return new CorsErrorResponseException(context.getCors(), "invalid_grant",
                "Hosted refresh was not authorized", Response.Status.BAD_REQUEST);
    }

    @Override
    public void close() {
    }
}
