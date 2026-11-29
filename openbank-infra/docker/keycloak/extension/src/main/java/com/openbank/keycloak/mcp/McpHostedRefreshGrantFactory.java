// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.keycloak.mcp;

import org.keycloak.Config;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.protocol.oidc.grants.OAuth2GrantType;
import org.keycloak.protocol.oidc.grants.OAuth2GrantTypeFactory;

public final class McpHostedRefreshGrantFactory implements OAuth2GrantTypeFactory {
    static boolean enabled() {
        return "true".equals(System.getenv("MCP_HOSTED_ABSOLUTE_LIFETIME_ENABLED"));
    }

    @Override
    public OAuth2GrantType create(KeycloakSession session) {
        return new McpHostedRefreshGrant();
    }

    @Override
    public String getId() {
        return McpHostedRefreshGrant.GRANT_TYPE;
    }

    @Override
    public String getShortcut() {
        return "obmcp-hosted-refresh";
    }

    @Override
    public void init(Config.Scope config) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
    }

    @Override
    public void close() {
    }
}
