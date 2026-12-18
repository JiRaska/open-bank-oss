// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslRequestWithoutPath
import au.com.dius.pact.consumer.dsl.PactDslResponse
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.openbank.account.infrastructure.elevation.ElevationUseDto
import com.openbank.account.infrastructure.elevation.LegalProcessElevationClient
import com.openbank.account.infrastructure.elevation.LiveElevationDto
import io.restassured.RestAssured.given
import io.restassured.response.ValidatableResponse
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/**
 * ADR-0406 slice 2: what account-service needs from legal-process to admit an elevated legal action.
 * Expected paths are literals; only the outgoing request is derived from the client's annotations,
 * so a client pointed at a wrong route fails here and a wrong literal fails the provider replay.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-legal-process-service", pactVersion = PactSpecVersion.V3)
class LegalProcessElevationPactConsumerTest {
    @Pact(consumer = "openbank-account-service", provider = "openbank-legal-process-service")
    fun livePact(builder: PactDslWithProvider): RequestResponsePact = builder.given(LIVE)
        .uponReceiving("GET the live admin elevation").live(ADMIN)
        .willRespondWith().status(200).elevation()

    @Pact(consumer = "openbank-account-service", provider = "openbank-legal-process-service")
    fun nonePact(builder: PactDslWithProvider): RequestResponsePact = builder.given(NONE)
        .uponReceiving("GET an admin elevation that does not exist").live(OTHER_ADMIN)
        .willRespondWith().status(404).toPact()

    @Pact(consumer = "openbank-account-service", provider = "openbank-legal-process-service")
    fun expiredPact(builder: PactDslWithProvider): RequestResponsePact = builder.given(EXPIRED)
        .uponReceiving("GET an admin elevation that has expired").live(ADMIN)
        .willRespondWith().status(404).toPact()

    @Pact(consumer = "openbank-account-service", provider = "openbank-legal-process-service")
    fun recordedPact(builder: PactDslWithProvider): RequestResponsePact = builder.given(LIVE)
        .uponReceiving("POST a use of a live admin elevation before the action runs").use(ID, ADMIN)
        .willRespondWith().status(200).elevation()

    @Pact(consumer = "openbank-account-service", provider = "openbank-legal-process-service")
    fun swappedPact(builder: PactDslWithProvider): RequestResponsePact = builder.given(LIVE)
        .uponReceiving("POST a use of an admin elevation held by another admin").use(ID, OTHER_ADMIN)
        .willRespondWith().status(409).toPact()

    @Pact(consumer = "openbank-account-service", provider = "openbank-legal-process-service")
    fun unknownUsePact(builder: PactDslWithProvider): RequestResponsePact = builder.given(NONE)
        .uponReceiving("POST a use of an unknown admin elevation").use(UNKNOWN_ID, OTHER_ADMIN)
        .willRespondWith().status(409).toPact()

    @Pact(consumer = "openbank-account-service", provider = "openbank-legal-process-service")
    fun expiredUsePact(builder: PactDslWithProvider): RequestResponsePact = builder.given(EXPIRED)
        .uponReceiving("POST a use of an expired admin elevation").use(ID, ADMIN)
        .willRespondWith().status(409).toPact()

    @Test
    @PactTestFor(pactMethod = "livePact")
    fun `a live elevation carries everything account verifies`(server: MockServer) =
        assertVerifiable(askLive(server, ADMIN))

    @Test
    @PactTestFor(pactMethod = "nonePact")
    fun `no elevation is a 404`(server: MockServer) {
        askLive(server, OTHER_ADMIN).statusCode(404)
    }

    @Test
    @PactTestFor(pactMethod = "expiredPact")
    fun `an expired elevation is a 404`(server: MockServer) {
        askLive(server, ADMIN).statusCode(404)
    }

    @Test
    @PactTestFor(pactMethod = "recordedPact")
    fun `a recorded use answers with the same elevation`(server: MockServer) =
        assertVerifiable(recordUse(server, ID, ADMIN))

    @Test
    @PactTestFor(pactMethod = "swappedPact")
    fun `another admin's elevation is refused`(server: MockServer) {
        recordUse(server, ID, OTHER_ADMIN).statusCode(409)
    }

    @Test
    @PactTestFor(pactMethod = "unknownUsePact")
    fun `an unknown elevation is refused`(server: MockServer) {
        recordUse(server, UNKNOWN_ID, OTHER_ADMIN).statusCode(409)
    }

    @Test
    @PactTestFor(pactMethod = "expiredUsePact")
    fun `an expired elevation is refused`(server: MockServer) {
        recordUse(server, ID, ADMIN).statusCode(409)
    }

    private fun PactDslRequestWithoutPath.live(subject: String) =
        path("/api/v1/internal/admin-elevations/live").query("subject=$subject").method("GET")

    private fun PactDslRequestWithoutPath.use(id: String, subject: String) =
        path("/api/v1/internal/admin-elevations/$id/uses").method("POST")
            .headers(mapOf("Content-Type" to "application/json"))
            .body("""{"subject":"$subject","method":"POST","path":"$ACTION"}""")

    private fun PactDslResponse.elevation(): RequestResponsePact =
        headers(mapOf("Content-Type" to "application/json", "Cache-Control" to "no-store")).body(
            newJsonBody { body ->
                body.stringValue("id", ID)
                body.stringValue("subject", ADMIN)
                body.array("roles") { it.stringValue("ROLE_LEGAL_APPROVER") }
                body.stringValue("access", "WRITE")
                body.stringMatcher("expiresAt", "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}.*Z", "2099-01-01T00:00:00Z")
            }.build(),
        ).toPact()

    private fun askLive(server: MockServer, subject: String): ValidatableResponse =
        given().baseUri(server.getUrl()).queryParam("subject", subject).get(clientPath("live")).then()

    private fun recordUse(server: MockServer, id: String, subject: String): ValidatableResponse =
        given().baseUri(server.getUrl()).contentType("application/json")
            .body(jacksonObjectMapper().writeValueAsString(ElevationUseDto(subject, "POST", ACTION)))
            .post(clientPath("use").replace("{elevationId}", id)).then()

    /** The route the production client really calls. */
    private fun clientPath(method: String): String {
        val type = LegalProcessElevationClient::class.java
        val root = type.getAnnotation(jakarta.ws.rs.Path::class.java).value
        return root + type.methods.single { it.name == method }.getAnnotation(jakarta.ws.rs.Path::class.java).value
    }

    private fun assertVerifiable(response: ValidatableResponse) {
        val body = response.statusCode(200).extract().body().asString()
        val elevation = jacksonObjectMapper().findAndRegisterModules().readValue<LiveElevationDto>(body).toVerified()
        assertThat(elevation?.id).isEqualTo(ID)
        assertThat(elevation?.subject).isEqualTo(ADMIN)
        assertThat(elevation?.roles).containsExactly("ROLE_LEGAL_APPROVER")
        assertThat(elevation?.expiresAt).isNotNull()
    }

    private companion object {
        const val LIVE = "a live admin elevation for the requested admin"
        const val NONE = "no admin elevation for the requested admin"
        const val EXPIRED = "an expired admin elevation for the requested admin"
        const val ID = "e1e1e1e1-0000-4000-8000-000000000001"
        const val UNKNOWN_ID = "e1e1e1e1-0000-4000-8000-000000000002"
        const val ADMIN = "pact-elevated-admin"
        const val OTHER_ADMIN = "pact-other-admin"
        const val ACTION = "/api/v1/protected-account-requests/1/proposal/approve"
    }
}
