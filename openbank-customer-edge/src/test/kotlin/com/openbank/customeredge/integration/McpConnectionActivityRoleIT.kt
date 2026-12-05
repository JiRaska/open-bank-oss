// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.integration

import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import org.junit.jupiter.api.Test

/**
 * #16650: the connection-activity route over real HTTP, so the class-level
 * `@RolesAllowed("ROLE_CUSTOMER")` on CustomerEdgeResource is what is under test — a unit test
 * that constructs the resource cannot see it. A staff token and a service-account token are both
 * refused before the handler runs; the control shows a customer token reaches the handler (which
 * answers 404 because MCP connect is off by default), so the 403s are the role check and not an
 * unserved route.
 */
@QuarkusTest
class McpConnectionActivityRoleIT {

    @Test
    @TestSecurity(user = "staff-operator", roles = ["ROLE_OPERATOR", "ROLE_ADMIN"])
    @OidcSecurity(claims = [Claim(key = "azp", value = "openbank-admin-ui")])
    fun `a staff-realm token is refused`() {
        When { get(ROUTE) } Then { statusCode(403) }
    }

    @Test
    @TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_OPERATOR", "ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = "service-account-openbank-edge"),
        ],
    )
    fun `a service-account token is refused`() {
        When { get(ROUTE) } Then { statusCode(403) }
    }

    @Test
    @TestSecurity(user = "customer:$PARTY", roles = ["ROLE_CUSTOMER"])
    @OidcSecurity(claims = [Claim(key = "party_id", value = PARTY), Claim(key = "azp", value = "openbank-app")])
    fun `control - a customer token reaches the handler`() {
        When { get(ROUTE) } Then { statusCode(404) }
    }

    private companion object {
        const val PARTY = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"
        const val ROUTE = "/customer/v1/mcp/connections/c0ffee00-aaaa-4bbb-8ccc-16650a000001/activity"
    }
}
