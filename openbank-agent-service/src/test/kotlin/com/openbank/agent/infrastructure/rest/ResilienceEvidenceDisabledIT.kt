// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.infrastructure.rest

import com.openbank.agent.infrastructure.client.ResilienceEvaluationReader
import com.openbank.libs.testing.containers.PostgresTestResource
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@QuarkusTest
@QuarkusTestResource(
    PostgresTestResource::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_agent_it")],
)
class ResilienceEvidenceDisabledIT {
    private val path = "/agent/resilience/entities/e/establishments/b/arrangements/a/evaluations/" +
        "fdfe13a6-d4ca-4c48-bb2c-1d70084fb5a4"

    private val reader = mockk<ResilienceEvaluationReader>()

    @BeforeEach
    fun installReader() {
        QuarkusMock.installMockForType(reader, ResilienceEvaluationReader::class.java)
    }

    @Test
    @TestSecurity(user = "risk", roles = ["ROLE_RISK"])
    fun `production default returns 404 and never contacts upstream`() {
        given().`when`().get(path).then().statusCode(404)
        verify(exactly = 0) { reader.read(any(), any(), any(), any()) }
    }
}
