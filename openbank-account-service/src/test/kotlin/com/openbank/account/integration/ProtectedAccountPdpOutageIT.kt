// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.libs.authz.OpaSidecarPolicyDecisionPoint
import com.openbank.libs.authz.PolicyDecisionPoint
import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * The production OPA client against a port nothing listens on, so every decision is a connection
 * failure. Needed because the module's `MockAuthzProducer` otherwise allows everything in tests.
 */
@Alternative
@ApplicationScoped
class UnreachableOpa : PolicyDecisionPoint by OpaSidecarPolicyDecisionPoint(baseUrl = "http://localhost:1")

/** The 503 the spec publishes for both protection reads: enforced authorization with no reachable PDP. */
@QuarkusTest
@TestProfile(ProtectedAccountPdpOutageIT.Profile::class)
class ProtectedAccountPdpOutageIT {
    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true

        override fun getConfigOverrides() = mapOf(
            "openbank.protected-account.product-id" to ProtectedAccountApiIT.PRODUCT,
            "authz.enforce" to "true",
        )

        override fun getEnabledAlternatives(): MutableSet<Class<*>> =
            mutableSetOf(StubPartyDirectory::class.java, VerifiedCourtNotice::class.java, UnreachableOpa::class.java)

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
    fun `both protection reads answer 503 when no authorization decision can be reached`() {
        // an unknown subject would be 404, so the 503 is decided before the read
        listOf("parties", "accounts").forEach { subject ->
            val body = given().get("/api/v1/$subject/${UUID.randomUUID()}/protection").then().statusCode(503)
                .extract().asString()
            assertThat(body).describedAs(subject).contains("POLICY_DECISION_POINT_UNAVAILABLE")
        }
    }
}
