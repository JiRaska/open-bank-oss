// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.infrastructure.rest

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import org.junit.jupiter.api.Test

@QuarkusTest
@QuarkusTestResource(
    PostgresTestResource::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_agent_it")],
)
class ResilienceEvidenceAuthzIT {
    private val path = "/agent/resilience/entities/e/establishments/b/arrangements/a/evaluations/" +
        "fdfe13a6-d4ca-4c48-bb2c-1d70084fb5a4"

    @Test
    fun `anonymous caller is rejected`() {
        given().`when`().get(path).then().statusCode(401)
    }

    @Test
    @TestSecurity(user = "customer", roles = ["ROLE_CUSTOMER"])
    fun `customer role is rejected`() {
        given().`when`().get(path).then().statusCode(403)
    }
}
