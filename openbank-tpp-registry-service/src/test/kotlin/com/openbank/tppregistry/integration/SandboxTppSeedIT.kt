// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.tppregistry.integration

import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test

/** The synthetic TPPs are registered under the identifier that a PSD2 certificate carries (#15016). */
@QuarkusTest
@QuarkusTestResource(TppRegistryMissingQueryParamIT.InMemoryKafkaResource::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_tpp_registry_it")],
)
@TestSecurity(user = "seed-probe", roles = ["ROLE_API"])
class SandboxTppSeedIT {

    @Test
    fun `the sandbox TPP is authorised in both roles`() {
        listOf("AISP", "PISP").forEach { role ->
            check("PSDCZ-CNB-SANDBOX001", role).statusCode(200).body("authorized", equalTo(true))
        }
    }

    @Test
    fun `the second one may not initiate payments`() {
        check("PSDCZ-CNB-SANDBOX002", "AISP").statusCode(200).body("authorized", equalTo(true))
        check("PSDCZ-CNB-SANDBOX002", "PISP").statusCode(403).body("authorized", equalTo(false))
    }

    private fun check(tppId: String, role: String) =
        given().queryParam("tppId", tppId).queryParam("role", role).get("/api/v1/tpp-registry/check").then()
}
