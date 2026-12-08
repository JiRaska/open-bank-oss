// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.keycloak.mcp;

import org.keycloak.events.Event;
import org.keycloak.events.EventListenerProviderFactory;
import org.keycloak.events.EventType;
import org.keycloak.models.ClientModel;
import org.keycloak.models.ClientProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RealmProvider;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.function.BiFunction;

final class McpFamilyRevocationListenerTests {
    private static final String REASON = McpFamilyRevocationListener.REUSE_REASON;
    private static final String SUBJECT = "9a7e0c1e-0385-4d00-8000-00000000a11c";
    private static final String REF = "4701bb9a7a23a5201f16726f3a2cf5f0";
    private static int checks;

    public static void main(String[] args) {
        check(McpFamilyRevocationListener.isFamilyRevocation(
                EventType.REFRESH_TOKEN_ERROR, "invalid_token", Map.of("reason", REASON)));
        check(!McpFamilyRevocationListener.isFamilyRevocation(
                EventType.REFRESH_TOKEN_ERROR, "invalid_token", Map.of("reason", "Session doesn't have required client")));
        check(!McpFamilyRevocationListener.isFamilyRevocation(
                EventType.REFRESH_TOKEN_ERROR, "invalid_token", Map.of("reason", REASON + " ")));
        check(!McpFamilyRevocationListener.isFamilyRevocation(
                EventType.REFRESH_TOKEN_ERROR, "invalid_token", Map.of("reason", REASON.toLowerCase())));
        check(!McpFamilyRevocationListener.isFamilyRevocation(
                EventType.REFRESH_TOKEN_ERROR, "invalid_client_credentials", Map.of("reason", REASON)));
        check(!McpFamilyRevocationListener.isFamilyRevocation(EventType.REFRESH_TOKEN, null, Map.of("reason", REASON)));
        check(!McpFamilyRevocationListener.isFamilyRevocation(EventType.REFRESH_TOKEN_ERROR, "invalid_token", null));
        check(!McpFamilyRevocationListener.isFamilyRevocation(null, null, null));

        byte[] key = "k".repeat(32).getBytes(StandardCharsets.UTF_8);
        String ref = McpFamilyRevocationListener.subjectRef(key, SUBJECT);
        check(REF.equals(ref), "independent HMAC-SHA256 vector, truncated to 16 bytes");
        check(ref.matches("[0-9a-f]{32}"));
        check(ref.equals(McpFamilyRevocationListener.subjectRef(key, SUBJECT)));
        check(!ref.equals(McpFamilyRevocationListener.subjectRef(
                "x".repeat(32).getBytes(StandardCharsets.UTF_8), SUBJECT)));
        check("unkeyed".equals(McpFamilyRevocationListener.subjectRef(new byte[0], SUBJECT)));
        check("unkeyed".equals(McpFamilyRevocationListener.subjectRef(null, SUBJECT)));
        check("unkeyed".equals(McpFamilyRevocationListener.subjectRef(key, null)));
        check("unkeyed".equals(McpFamilyRevocationListener.subjectRef(key, "")));

        String line = McpFamilyRevocationListener.line("mcp-hosted-reference", ref);
        check(line.equals("event=mcp_refresh_family_revoked client_id=mcp-hosted-reference subject_ref=" + ref));
        check(!line.contains(SUBJECT));
        check(McpFamilyRevocationListener.line("https://chatgpt.com/oauth/client.json", ref).contains(
                "client_id=https://chatgpt.com/oauth/client.json "), "URL-shaped MCP client ids stay intact");

        String token = "raw-refresh-token-fixture";
        String successor = "raw-successor-token-fixture";
        String sessionId = "raw-session-id-fixture";
        String ip = "192.0.2.44";
        Event event = event("mcp-hosted-reference", "realm", Map.of(
                "reason", REASON,
                "refresh_token_sub", SUBJECT,
                "refresh_token", token,
                "successor_token", successor,
                "session_state", sessionId,
                "ip_address", ip));
        String minimised = new McpFamilyRevocationListener(session("H"), key).eventLine(event);
        check(minimised != null);
        check(minimised.equals("event=mcp_refresh_family_revoked client_id=mcp-hosted-reference subject_ref=" + REF));
        for (String raw : new String[] {SUBJECT, token, successor, sessionId, ip}) {
            check(!minimised.contains(raw), "raw event field must never reach the line");
        }
        check(new McpFamilyRevocationListener(session(null), key).eventLine(event) == null,
                "a client without the MCP tier marker is ignored");
        check(new McpFamilyRevocationListener(session("H"), new byte[0]).eventLine(event).endsWith(
                "subject_ref=unkeyed"));
        check(new McpFamilyRevocationListener(session("H"), key).eventLine(
                event("unknown-client", "realm", Map.of("reason", REASON))) == null);
        check(new McpFamilyRevocationListener(session("H"), key).eventLine(
                event("mcp-hosted-reference", "unknown-realm", Map.of("reason", REASON))) == null);
        Event wrongReason = event("mcp-hosted-reference", "realm", Map.of("reason", REASON + "x"));
        check(new McpFamilyRevocationListener(session("H"), key).eventLine(wrongReason) == null);

        boolean registered = ServiceLoader.load(EventListenerProviderFactory.class).stream()
                .anyMatch(provider -> provider.type() == McpFamilyRevocationListenerFactory.class);
        check(registered, "the event-listener factory is registered through ServiceLoader");
        check("openbank-mcp-family-revocation".equals(new McpFamilyRevocationListenerFactory().getId()));

        System.out.printf("MCP family revocation listener: %d checks passed%n", checks);
    }

    private static Event event(String clientId, String realmId, Map<String, String> details) {
        Event event = new Event();
        event.setType(EventType.REFRESH_TOKEN_ERROR);
        event.setError("invalid_token");
        event.setClientId(clientId);
        event.setRealmId(realmId);
        event.setDetails(details);
        return event;
    }

    private static KeycloakSession session(String tier) {
        ClientModel client = fixture(ClientModel.class, (method, arguments) -> switch (method) {
            case "getAttribute" -> "openbank.mcp.tier".equals(arguments[0]) ? tier : null;
            default -> throw new UnsupportedOperationException(method);
        });
        RealmModel realm = fixture(RealmModel.class, (method, arguments) -> {
            throw new UnsupportedOperationException(method);
        });
        RealmProvider realms = fixture(RealmProvider.class, (method, arguments) -> switch (method) {
            case "getRealm" -> "realm".equals(arguments[0]) ? realm : null;
            default -> throw new UnsupportedOperationException(method);
        });
        ClientProvider clients = fixture(ClientProvider.class, (method, arguments) -> switch (method) {
            case "getClientByClientId" -> "mcp-hosted-reference".equals(arguments[1]) ? client : null;
            default -> throw new UnsupportedOperationException(method);
        });
        return fixture(KeycloakSession.class, (method, arguments) -> switch (method) {
            case "realms" -> realms;
            case "clients" -> clients;
            default -> throw new UnsupportedOperationException(method);
        });
    }

    private static <T> T fixture(Class<T> type, BiFunction<String, Object[], Object> methods) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, arguments) -> methods.apply(method.getName(), arguments)));
    }

    private static void check(boolean ok) {
        check(ok, "listener invariant failed");
    }

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) {
            throw new AssertionError(message);
        }
    }
}
