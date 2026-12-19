// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Path

/**
 * Device revocation exempts the verified customer edge from the staff checker (#19204). The edge is
 * recognised by `azp` together with the username `service-account-openbank-edge`, so the exemption rests
 * on that username belonging to the edge's service account alone. The closed login flows are defence in
 * depth: a person logging in through the client would carry their own username and not match. This reads
 * the realm template; it cannot see a running realm. See docs/threat-models/openbank-sca-service.md.
 */
class CustomerEdgeClientAssumptionTest {
    private val realm = ObjectMapper().readTree(
        Path.of(System.getProperty("openbank.test.keycloak-templates"), "realm-template.json").toFile(),
    )
    private val edge = realm["clients"].single { it["clientId"].asText() == "openbank-edge" }

    @Test
    fun `the edge client is confidential and offers no human login or exchange flow`() {
        // Explicit false: for the standard flow, a missing key means enabled.
        for (flag in CLOSED_FLAGS) {
            assertThat(edge[flag]?.isBoolean == true && !edge[flag].asBoolean()).`as`(flag).isTrue()
        }
        // These are off unless an attribute turns them on.
        for (attribute in OPT_IN_FLOWS) {
            assertThat(edge.path("attributes").path(attribute).asText("false")).`as`(attribute).isEqualTo("false")
        }
        // A client with its own authorization settings could be opened as a token-exchange target.
        assertThat(edge.has("authorizationSettings")).isFalse()
    }

    @Test
    fun `the edge username belongs to its service account alone`() {
        val holders = realm["users"].filter { it["username"].asText() == "service-account-openbank-edge" }
        assertThat(holders.map { it.path("serviceAccountClientId").asText() }).containsExactly("openbank-edge")
        assertThat(holders.single().has("credentials")).isFalse()
        assertThat(realm["editUsernameAllowed"].asBoolean()).isFalse()
        assertThat(realm["registrationAllowed"].asBoolean()).isFalse()
    }

    private companion object {
        val CLOSED_FLAGS =
            listOf("publicClient", "standardFlowEnabled", "implicitFlowEnabled", "directAccessGrantsEnabled")
        val OPT_IN_FLOWS = listOf(
            "oauth2.device.authorization.grant.enabled",
            "oidc.ciba.grant.enabled",
            "standard.token.exchange.enabled",
            "oauth2.jwt.authorization.grant.enabled",
        )
    }
}
