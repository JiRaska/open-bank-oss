// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

@QuarkusTest
@TestProfile(ResilienceOutboxDispatchIT.DispatchProfile::class)
@QuarkusTestResource(ResiliencePostgresResource::class)
@QuarkusTestResource(value = ResilienceKafkaResource::class, restrictToAnnotatedClass = true)
class EntityGrantAdminRoutingIT {
    @Test
    fun `openapi declares authenticated grant routes`() {
        val specification = checkNotNull(javaClass.getResource("/openapi.yaml")).readText()
        assertThat(specification).contains(
            "/api/v1/entity-access-grants/proposals:",
            "/api/v1/entity-access-grants/proposals/{id}/approve:",
            "/api/v1/entity-access-grants/{id}/revoke:",
            "bearerAuth",
        )
    }

    @Test
    @TestSecurity(user = "test-administrator", roles = ["ROLE_ADMIN"])
    fun `admin role without verified JWT is denied through HTTP`() {
        given()
            .contentType("application/json")
            .body(
                """
                {"personId":"person","entityId":"entity","validFrom":"2026-01-01T00:00:00Z",
                 "expiresAt":"2030-01-01T00:00:00Z","reason":"test"}
                """.trimIndent(),
            )
            .post("/api/v1/entity-access-grants/proposals")
            .then()
            .statusCode(403)
    }
}
