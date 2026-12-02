// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.keycloak.mcp;

import org.keycloak.events.EventType;

import java.nio.charset.StandardCharsets;
import java.util.Map;

final class McpFamilyRevocationListenerTests {
    private static final String REASON = McpFamilyRevocationListener.REUSE_REASON;

    public static void main(String[] args) {
        check(McpFamilyRevocationListener.isFamilyRevocation(
                EventType.REFRESH_TOKEN_ERROR, "invalid_token", Map.of("reason", REASON)));
        check(!McpFamilyRevocationListener.isFamilyRevocation(
                EventType.REFRESH_TOKEN_ERROR, "invalid_token", Map.of("reason", "Session doesn't have required client")));
        check(!McpFamilyRevocationListener.isFamilyRevocation(
                EventType.REFRESH_TOKEN_ERROR, "invalid_client_credentials", Map.of("reason", REASON)));
        check(!McpFamilyRevocationListener.isFamilyRevocation(EventType.REFRESH_TOKEN, null, Map.of("reason", REASON)));
        check(!McpFamilyRevocationListener.isFamilyRevocation(EventType.REFRESH_TOKEN_ERROR, "invalid_token", null));

        byte[] key = "k".repeat(32).getBytes(StandardCharsets.UTF_8);
        String ref = McpFamilyRevocationListener.subjectRef(key, "9a7e0c1e-0385-4d00-8000-00000000a11c");
        check(ref.matches("[0-9a-f]{32}"));
        check(ref.equals(McpFamilyRevocationListener.subjectRef(key, "9a7e0c1e-0385-4d00-8000-00000000a11c")));
        check(!ref.equals(McpFamilyRevocationListener.subjectRef(
                "x".repeat(32).getBytes(StandardCharsets.UTF_8), "9a7e0c1e-0385-4d00-8000-00000000a11c")));
        check("unkeyed".equals(McpFamilyRevocationListener.subjectRef(new byte[0], "9a7e0c1e")));
        check("unkeyed".equals(McpFamilyRevocationListener.subjectRef(key, null)));
        String line = McpFamilyRevocationListener.line("mcp-hosted-reference", ref);
        check(line.equals("event=mcp_refresh_family_revoked client_id=mcp-hosted-reference subject_ref=" + ref));
        check(!line.contains("9a7e0c1e"));
        System.out.println("MCP family revocation listener: 12 checks passed");
    }

    private static void check(boolean ok) {
        if (!ok) {
            throw new AssertionError();
        }
    }
}
