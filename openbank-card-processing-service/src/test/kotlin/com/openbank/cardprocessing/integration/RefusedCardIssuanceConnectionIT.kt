// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.cardprocessing.integration

import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * card-issuance itself refuses the connection. The token client is off so the failure is the
 * connection, not the token mint that otherwise happens first.
 *
 * Authorisation looks the card up before it asks for a decision, so a refused connection fails on
 * the lookup and answers 503. The decision call's own decline is covered by
 * [com.openbank.cardprocessing.usecase.CardIssuanceAdapterTest].
 */
@QuarkusTest
@QuarkusTestResource(
    com.openbank.libs.testing.containers.PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_card_processing_it")],
)
@TestProfile(RefusedCardIssuanceConnectionIT.ClosedIssuanceProfile::class)
@TestSecurity(user = "card-issuance-it", roles = ["ROLE_ADMIN"])
class RefusedCardIssuanceConnectionIT {

    class ClosedIssuanceProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.outbox.dispatch-enabled" to "false",
            "openbank.card-processing.sandbox-acquirer-enabled" to "true",
            "quarkus.oidc-client.enabled" to "false",
            "quarkus.rest-client.card-issuance-api.url" to "http://127.0.0.1:1",
            "quarkus.rest-client.card-issuance-api.connect-timeout" to "1000",
        )
    }

    @Test
    fun `a refused card-issuance connection refuses a token with 503`() {
        given()
            .contentType(ContentType.JSON)
            .header("Idempotency-Key", "it-refused-token-1")
            .body(
                """{"cardId":"${UUID.randomUUID()}","requestorId":"wallet-apple","requestorLabel":"Apple Pay"}""",
            )
            .post("/api/v1/card-tokens")
            .then()
            .statusCode(SERVICE_UNAVAILABLE)
            .body("reason", equalTo("ISSUER_UNAVAILABLE"))
    }

    @Test
    fun `a refused card-issuance connection refuses an authorisation with 503`() {
        given()
            .contentType(ContentType.JSON)
            .header("Idempotency-Key", "it-refused-auth-1")
            .body(
                """{"cardId":"${UUID.randomUUID()}","amountMinorUnits":1000,"currencyCode":"CZK","channel":"ONLINE"}""",
            )
            .post("/api/v1/card-authorizations")
            .then()
            .statusCode(SERVICE_UNAVAILABLE)
            .body("reason", equalTo("ISSUER_UNAVAILABLE"))
    }

    private companion object {
        const val SERVICE_UNAVAILABLE = 503
    }
}
