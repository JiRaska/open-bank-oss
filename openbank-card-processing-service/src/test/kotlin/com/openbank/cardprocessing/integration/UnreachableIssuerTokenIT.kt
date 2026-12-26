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
 * The real card-issuance client, with the `card-issuer` token endpoint pointed at a closed port.
 *
 * A mocked client cannot raise `OidcClientException`: the token is minted by the filter before the
 * request is sent. This is the failure the API fuzz saw as 500 on token provisioning, authorisation
 * and the sandbox purchase.
 */
@QuarkusTest
@QuarkusTestResource(
    com.openbank.libs.testing.containers.PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_card_processing_it")],
)
@TestProfile(UnreachableIssuerTokenIT.ClosedTokenIssuerProfile::class)
@TestSecurity(user = "card-issuer-it", roles = ["ROLE_ADMIN"])
class UnreachableIssuerTokenIT {

    class ClosedTokenIssuerProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.outbox.dispatch-enabled" to "false",
            "openbank.card-processing.sandbox-acquirer-enabled" to "true",
            "quarkus.oidc-client.enabled" to "true",
            "quarkus.oidc-client.card-issuer.enabled" to "true",
            "quarkus.oidc-client.card-issuer.auth-server-url" to CLOSED,
            "quarkus.oidc-client.card-issuer.connection-timeout" to "1S",
            "quarkus.rest-client.card-issuance-api.url" to CLOSED,
        )
    }

    @Test
    fun `an unreachable token issuer refuses a token with 503`() {
        given()
            .contentType(ContentType.JSON)
            .header("Idempotency-Key", "it-issuer-token-1")
            .body(
                """{"cardId":"${UUID.randomUUID()}","requestorId":"wallet-apple","requestorLabel":"Apple Pay"}""",
            )
            .post("/api/v1/card-tokens")
            .then()
            .statusCode(SERVICE_UNAVAILABLE)
            .body("reason", equalTo("ISSUER_UNAVAILABLE"))
    }

    @Test
    fun `an unreachable token issuer refuses an authorisation with 503`() {
        given()
            .contentType(ContentType.JSON)
            .header("Idempotency-Key", "it-issuer-auth-1")
            .body(
                """{"cardId":"${UUID.randomUUID()}","amountMinorUnits":1000,"currencyCode":"CZK","channel":"ONLINE"}""",
            )
            .post("/api/v1/card-authorizations")
            .then()
            .statusCode(SERVICE_UNAVAILABLE)
            .body("reason", equalTo("ISSUER_UNAVAILABLE"))
    }

    @Test
    fun `an unreachable token issuer refuses a sandbox purchase with 503`() {
        given()
            .contentType(ContentType.JSON)
            .body(
                """
                {"idempotencyKey":"it-issuer-buy-1","cardId":"${UUID.randomUUID()}",
                 "amountMinorUnits":1000,"currencyCode":"CZK","channel":"ONLINE","clearImmediately":false}
                """.trimIndent(),
            )
            .post("/api/v1/sandbox/acquirer/purchase")
            .then()
            .statusCode(SERVICE_UNAVAILABLE)
            .body("reason", equalTo("ISSUER_UNAVAILABLE"))
    }

    private companion object {
        const val CLOSED = "http://127.0.0.1:1"
        const val SERVICE_UNAVAILABLE = 503
    }
}
