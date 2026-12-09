// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.keycloak.mcp;

import org.jboss.logging.Logger;
import org.keycloak.events.Event;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.models.ClientModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/**
 * #16608 / ADR-0384: reports a refresh-token FAMILY REVOCATION on an MCP client as one log line.
 *
 * <p>ADR-0383 D2 sets {@code refreshTokenMaxReuse} 0: replaying a rotated refresh token revokes the
 * whole token family, which is the strongest sign a refresh token was stolen. Neither mcp-service nor
 * delegation-service ever sees a refresh token, so only the authorization server can report it.
 * Measured on the pinned Keycloak 26.8.2-3 (local, 2026-12-02): the replay emits exactly one
 * {@code REFRESH_TOKEN_ERROR} with {@code error=invalid_token} and detail
 * {@code reason="Maximum allowed refresh token reuse exceeded"}; the successor token's later refusal
 * carries a different reason and is not counted, so one replay is one line.
 *
 * <p>Data minimisation: the line carries the client id (only clients carrying the
 * {@code openbank.mcp.tier} attribute, so a bounded, allowlisted set) and a KEYED subject reference
 * (HMAC-SHA256 of the subject, truncated) — never the raw subject, token material, session id or IP.
 * Without a configured key the reference is {@code unkeyed}, never the raw value.
 */
public final class McpFamilyRevocationListener implements EventListenerProvider {
    static final String REUSE_REASON = "Maximum allowed refresh token reuse exceeded";
    static final String LOG_CATEGORY = "openbank.mcp.family_revocation";
    static final String UNKEYED = "unkeyed";
    private static final int REF_BYTES = 16;
    private static final Logger LOG = Logger.getLogger(LOG_CATEGORY);

    private final KeycloakSession session;
    private final byte[] subjectKey;

    McpFamilyRevocationListener(KeycloakSession session, byte[] subjectKey) {
        this.session = session;
        this.subjectKey = subjectKey;
    }

    @Override
    public void onEvent(Event event) {
        String line = eventLine(event);
        if (line != null) {
            LOG.warn(line);
        }
    }

    /** Returns the one minimised line for an MCP family revocation, or {@code null} for every other event. */
    String eventLine(Event event) {
        if (!isFamilyRevocation(event.getType(), event.getError(), event.getDetails())) {
            return null;
        }
        if (!isMcpClient(event.getRealmId(), event.getClientId())) {
            return null;
        }
        String subject = Optional.ofNullable(event.getDetails()).map(d -> d.get("refresh_token_sub")).orElse(null);
        return line(event.getClientId(), subjectRef(subjectKey, subject));
    }

    @Override
    public void onEvent(AdminEvent event, boolean includeRepresentation) {
        // admin events are not refresh-token reuse
    }

    @Override
    public void close() {
        // stateless
    }

    private boolean isMcpClient(String realmId, String clientId) {
        if (clientId == null || realmId == null) {
            return false;
        }
        RealmModel realm = session.realms().getRealm(realmId);
        ClientModel client = realm == null ? null : session.clients().getClientByClientId(realm, clientId);
        return client != null && client.getAttribute("openbank.mcp.tier") != null;
    }

    /** True only for the one event a refresh-token replay produces (measured, see the class KDoc). */
    static boolean isFamilyRevocation(EventType type, String error, Map<String, String> details) {
        return type == EventType.REFRESH_TOKEN_ERROR
                && "invalid_token".equals(error)
                && details != null
                && REUSE_REASON.equals(details.get("reason"));
    }

    /** The structured line; both values are bounded and carry no raw identifier. */
    static String line(String clientId, String subjectRef) {
        return "event=mcp_refresh_family_revoked client_id=" + clientId + " subject_ref=" + subjectRef;
    }

    /** HMAC-SHA256(key, subject), first 16 bytes hex; {@code unkeyed} without a key or subject. */
    static String subjectRef(byte[] key, String subject) {
        if (key == null || key.length == 0 || subject == null || subject.isEmpty()) {
            return UNKEYED;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] digest = mac.doFinal(subject.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, REF_BYTES);
        } catch (GeneralSecurityException e) {
            return UNKEYED;
        }
    }
}
