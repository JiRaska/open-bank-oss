// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.infrastructure.rest

import com.openbank.agent.application.CreditOfficerService
import com.openbank.agent.domain.credit.CreditOfficerBrief
import com.openbank.agent.domain.credit.CreditOfficerBriefContent
import com.openbank.agent.domain.credit.CreditOfficerPolicy
import com.openbank.libs.testing.containers.PostgresTestResource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import jakarta.ws.rs.ForbiddenException
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(
    PostgresTestResource::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_agent_it")],
)
class CreditOfficerResourceAuthzIT {
    private val applicationId = UUID.randomUUID()
    private val briefId = UUID.randomUUID()
    private lateinit var service: CreditOfficerService

    @BeforeEach
    fun installService() {
        service = mockk()
        every { service.capability() } returns CreditOfficerService.Capability(
            available = false,
            mode = null,
            defaultModel = null,
            models = emptyList(),
        )
        coEvery { service.generate(any(), any(), any()) } returns CreditOfficerBrief(
            id = briefId,
            applicationId = applicationId,
            brief = CreditOfficerBriefContent(
                summary = "Credit officer evidence brief.",
                facts = emptyList(),
                openItems = emptyList(),
                memo = "Review the cited dossier evidence and open items.",
                customerExplanation = "The cited evidence and outstanding items are available for review.",
                sources = emptyList(),
                dossierOpenItems = emptyList(),
                policy = CreditOfficerPolicy("REFER", emptyList(), emptyList(), emptyMap(), null),
            ),
            dossierHash = "a".repeat(64),
            modelId = "sandbox",
            promptVersion = "credit-officer.v1",
            actor = "officer",
            createdAt = Instant.now(),
        )
        QuarkusMock.installMockForType(service, CreditOfficerService::class.java)
    }

    @Test
    fun `anonymous callers receive 401 on every credit officer surface`() {
        given().`when`().get("/agent/credit-officer/capability").then().statusCode(401)
        given().contentType(ContentType.JSON).body("{}").`when`()
            .post("/agent/credit-officer/$applicationId/briefs").then().statusCode(401)
        given().`when`().get("/agent/credit-officer/briefs/$briefId").then().statusCode(401)
        given().`when`().get("/agent/credit-officer/applications/$applicationId/briefs/latest")
            .then().statusCode(401)
        given().contentType(ContentType.JSON).body("""{"action":"ACCEPT"}""").`when`()
            .post("/agent/credit-officer/briefs/$briefId/feedback").then().statusCode(401)
    }

    @Test
    @TestSecurity(user = "customer", roles = ["ROLE_CUSTOMER"])
    fun `customer role receives 403 on every credit officer surface`() {
        given().`when`().get("/agent/credit-officer/capability").then().statusCode(403)
        given().contentType(ContentType.JSON).body("{}").`when`()
            .post("/agent/credit-officer/$applicationId/briefs").then().statusCode(403)
        given().`when`().get("/agent/credit-officer/briefs/$briefId").then().statusCode(403)
        given().`when`().get("/agent/credit-officer/applications/$applicationId/briefs/latest")
            .then().statusCode(403)
        given().contentType(ContentType.JSON).body("""{"action":"ACCEPT"}""").`when`()
            .post("/agent/credit-officer/briefs/$briefId/feedback").then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "officer", roles = ["ROLE_LENDING_OFFICER"])
    fun `authorized unknown resources return 404`() {
        coEvery { service.get(briefId) } returns null
        coEvery { service.latest(applicationId) } returns null
        coEvery { service.feedback(briefId, "ACCEPT", null, "officer") } returns null

        given().`when`().get("/agent/credit-officer/briefs/$briefId").then().statusCode(404)
        given().`when`().get("/agent/credit-officer/applications/$applicationId/briefs/latest")
            .then().statusCode(404)
        given().contentType(ContentType.JSON).body("""{"action":"ACCEPT"}""").`when`()
            .post("/agent/credit-officer/briefs/$briefId/feedback").then().statusCode(404)
    }

    @Test
    @TestSecurity(user = "officer", roles = ["ROLE_LENDING_OFFICER"])
    fun `cross application dossier denial returns 403 without brief or feedback`() {
        coEvery { service.get(briefId) } throws ForbiddenException("application access denied")
        coEvery { service.feedback(briefId, "ACCEPT", null, "officer") } throws
            ForbiddenException("application access denied")

        given().`when`().get("/agent/credit-officer/briefs/$briefId").then().statusCode(403)
        given().contentType(ContentType.JSON).body("""{"action":"ACCEPT"}""").`when`()
            .post("/agent/credit-officer/briefs/$briefId/feedback").then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "officer", roles = ["ROLE_LENDING_OFFICER"])
    fun `generate requires a JSON body and accepts an empty object`() {
        given().contentType(ContentType.JSON).`when`()
            .post("/agent/credit-officer/$applicationId/briefs").then().statusCode(400)
        given().contentType(ContentType.JSON).body("{}").`when`()
            .post("/agent/credit-officer/$applicationId/briefs").then().statusCode(201)
    }
}
