// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.keycloak.mcp;

import java.util.Arrays;
import java.util.List;

/** Bank-only PAR profiles. The immutable request and signed receipt must identify the same profile. */
enum McpHostedConsentProfile {
    READ("hosted_read_90d", "mcp:hosted:read:90d", "openid"),
    READ_PROPOSE("hosted_read_propose_90d", "mcp:hosted:read-propose:90d", "mcp:payment:propose openid");

    static final long IDLE_SECONDS = java.time.Duration.ofDays(30).toSeconds();
    final String lifecycle;
    final String marker;
    final String scopes;

    McpHostedConsentProfile(String lifecycle, String marker, String remainder) {
        this.lifecycle = lifecycle;
        this.marker = marker;
        this.scopes = marker + " " + remainder;
    }

    static boolean requested(String normalized) {
        var scopeSet = List.of(normalized.split(" "));
        return Arrays.stream(values()).anyMatch(p -> scopeSet.contains(p.marker));
    }

    static McpHostedConsentProfile forScopes(String normalized) {
        return Arrays.stream(values()).filter(p -> p.scopes.equals(normalized)).findFirst().orElse(null);
    }

}
