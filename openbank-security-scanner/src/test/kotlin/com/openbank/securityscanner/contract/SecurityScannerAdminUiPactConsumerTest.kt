// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.securityscanner.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/**
 * Consumer contract for the Admin UI BFF's read-only Security screen (GET /api/v1/security/report
 * and the paged GET /api/v1/ict-incidents, both served by the Admin UI security API routes under
 * `openbank-admin-ui/src/app/api/security/`)..
 * The UI has no Pact runtime, so this test declares its literal HTTP shape from the provider side
 * (ADR-0063 git-pact, same pattern as flaky-test-hunter/case-coordinator-agent) and the provider
 * replay lives alongside it. Paths are LITERALS — never reflected off the server-side resource —
 * so a renamed route reddens this consumer test's provider replay, not just the mock.
 *
 * Response bodies are the fixture serialization (see [SecurityScannerPactFixtures]), so the
 * committed pact and the replayed app produce byte-identical JSON.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-security-scanner", pactVersion = PactSpecVersion.V3)
class SecurityScannerAdminUiPactConsumerTest {

    @Pact(consumer = "openbank-admin-ui", provider = "openbank-security-scanner")
    fun securityReportPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("a completed platform scan report is available")
        .uponReceiving("fetch the latest platform security report")
        .path("/api/v1/security/report")
        .method("GET")
        .matchHeader("Authorization", "Bearer [A-Za-z0-9._-]+", "Bearer pact-admin-token")
        .matchHeader("Accept", "application/json", "application/json")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(SecurityScannerPactFixtures.reportJson())
        .toPact()

    @Pact(consumer = "openbank-admin-ui", provider = "openbank-security-scanner")
    fun ictIncidentPagePact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("the ICT incident register holds one open incident")
        .uponReceiving("page the ICT incident register")
        .path("/api/v1/ict-incidents")
        .method("GET")
        .query("limit=200&offset=0")
        .matchHeader("Authorization", "Bearer [A-Za-z0-9._-]+", "Bearer pact-admin-token")
        .matchHeader("Accept", "application/json", "application/json")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(SecurityScannerPactFixtures.incidentsJson())
        .toPact()

    @Pact(consumer = "openbank-admin-ui", provider = "openbank-security-scanner")
    fun noReportYetPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no scan report exists yet")
        .uponReceiving("fetch the report before any scan completed")
        .path("/api/v1/security/report")
        .method("GET")
        .matchHeader("Authorization", "Bearer [A-Za-z0-9._-]+", "Bearer pact-admin-token")
        .matchHeader("Accept", "application/json", "application/json")
        .willRespondWith()
        .status(404)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(SecurityScannerPactFixtures.NO_REPORT_JSON)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "noReportYetPact")
    fun `admin UI receives 404 when no scan has completed`(mockServer: MockServer) {
        val message = given()
            .header("Authorization", "Bearer pact-admin-token")
            .header("Accept", "application/json")
            .`when`().get("${mockServer.getUrl()}/api/v1/security/report")
            .then().statusCode(404)
            .extract().jsonPath().getString("message")

        assertThat(message).contains("No scan completed yet")
    }

    @Test
    @PactTestFor(pactMethod = "securityReportPact")
    fun `admin UI receives the platform security report`(mockServer: MockServer) {
        val grade = given()
            .header("Authorization", "Bearer pact-admin-token")
            .header("Accept", "application/json")
            .`when`().get("${mockServer.getUrl()}/api/v1/security/report")
            .then().statusCode(200)
            .extract().jsonPath().getString("platformGrade")

        assertThat(grade).isEqualTo("A")
    }

    @Test
    @PactTestFor(pactMethod = "ictIncidentPagePact")
    fun `admin UI receives a page of ICT incidents`(mockServer: MockServer) {
        val incidentId = given()
            .header("Authorization", "Bearer pact-admin-token")
            .header("Accept", "application/json")
            .`when`().get("${mockServer.getUrl()}/api/v1/ict-incidents?limit=200&offset=0")
            .then().statusCode(200)
            .extract().jsonPath().getString("[0].id")

        assertThat(incidentId).isEqualTo(SecurityScannerPactFixtures.INCIDENT_ID.toString())
    }
}
