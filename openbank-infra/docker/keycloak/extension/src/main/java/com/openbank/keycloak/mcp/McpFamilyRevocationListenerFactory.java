// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.keycloak.mcp;

import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.EventListenerProviderFactory;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;

import java.nio.charset.StandardCharsets;

/**
 * Registers {@link McpFamilyRevocationListener} as {@code openbank-mcp-family-revocation}. The subject
 * key is {@code --spi-events-listener--openbank-mcp-family-revocation--subject-key} (env
 * {@code KC_SPI_EVENTS_LISTENER__OPENBANK_MCP_FAMILY_REVOCATION__SUBJECT_KEY}); unset means
 * {@code subject_ref=unkeyed}, never a raw subject.
 */
public class McpFamilyRevocationListenerFactory implements EventListenerProviderFactory {
    public static final String PROVIDER_ID = "openbank-mcp-family-revocation";

    static final String UNKEYED_WARNING = PROVIDER_ID + ": no subject-key configured; subject_ref will be 'unkeyed' "
            + "(set KC_SPI_EVENTS_LISTENER__OPENBANK_MCP_FAMILY_REVOCATION__SUBJECT_KEY)";
    private static final Logger LOG = Logger.getLogger(McpFamilyRevocationListenerFactory.class);

    private byte[] subjectKey = new byte[0];

    @Override
    public EventListenerProvider create(KeycloakSession session) {
        return new McpFamilyRevocationListener(session, subjectKey);
    }

    @Override
    public void init(Config.Scope config) {
        String key = config.get("subject-key");
        subjectKey = key == null ? new byte[0] : key.getBytes(StandardCharsets.UTF_8);
        if (subjectKey.length == 0) {
            // The degraded state must be visible at boot, not discovered from an alert's lines.
            LOG.warn(UNKEYED_WARNING);
        }
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        // nothing to wire
    }

    @Override
    public void close() {
        // stateless
    }

    @Override
    public String getId() {
        return PROVIDER_ID;
    }
}
