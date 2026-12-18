// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

/** The 503 the spec publishes for the party read: enforced authorization with no reachable PDP. */
@QuarkusTest
@TestProfile(ProtectedAccountPdpOutageIT.Profile::class)
class ProtectedAccountPdpOutageIT {
    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true

        override fun getConfigOverrides() = mapOf(
            "openbank.protected-account.product-id" to ProtectedAccountApiIT.PRODUCT,
            "authz.enforce" to "true",
            // Port 1: nothing listens there, so every decision is a connection failure.
            "opa.url" to "http://localhost:1",
        )

        override fun getEnabledAlternatives(): MutableSet<Class<*>> =
            mutableSetOf(StubPartyDirectory::class.java, VerifiedCourtNotice::class.java)

        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaRedisTestResource::class.java,
                mapOf("db" to "openbank_accounts_pdp_outage_it"),
            ),
        )
    }

    @Test
    @TestSecurity(user = "front-op", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "front-op"),
            Claim(key = "sub", value = "front-op"),
        ],
    )
    fun `party status answers 503 when no authorization decision can be reached`() {
        // an unknown party would be 404, so the 503 is decided before the read
        val body = given().get("/api/v1/parties/${UUID.randomUUID()}/protection").then().statusCode(503)
            .extract().asString()
        assertThat(body).contains("POLICY_DECISION_POINT_UNAVAILABLE")
    }
}
