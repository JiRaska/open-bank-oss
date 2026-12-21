// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.infrastructure.rest

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.agent.infrastructure.client.ResilienceEvaluationReader
import com.openbank.libs.testing.containers.PostgresTestResource
import io.mockk.every
import io.mockk.mockk
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import jakarta.ws.rs.ForbiddenException
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(
    PostgresTestResource::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_agent_it")],
)
@TestProfile(ResilienceEvidenceAuthzIT.EnabledProfile::class)
class ResilienceEvidenceAuthzIT {
    class EnabledProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.agent.resilience-evidence.enabled" to "true",
        )
    }

    private val path = "/agent/resilience/entities/e/establishments/b/arrangements/a/evaluations/" +
        "fdfe13a6-d4ca-4c48-bb2c-1d70084fb5a4"

    private val reader = mockk<ResilienceEvaluationReader>()

    @BeforeEach
    fun installReader() {
        QuarkusMock.installMockForType(reader, ResilienceEvaluationReader::class.java)
    }

    @Test
    @TestSecurity(user = "risk", roles = ["ROLE_RISK"])
    fun `risk caller reads requested scope`() {
        val id = UUID.fromString("fdfe13a6-d4ca-4c48-bb2c-1d70084fb5a4")
        every { reader.read("e", "b", "a", id) } returns jacksonObjectMapper().readTree("""{"snapshotId":"s"}""")
        given().`when`().get(path).then().statusCode(200).body("snapshotId", equalTo("s"))
    }

    @Test
    @TestSecurity(user = "risk", roles = ["ROLE_RISK"])
    fun `upstream scope denial is preserved`() {
        every { reader.read(any(), any(), any(), any()) } throws ForbiddenException()
        given().`when`().get(path).then().statusCode(403)
    }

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
