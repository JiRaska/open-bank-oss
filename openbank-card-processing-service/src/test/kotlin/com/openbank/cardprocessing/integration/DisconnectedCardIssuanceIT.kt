// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.cardprocessing.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import com.sun.net.httpserver.HttpServer
import io.agroal.api.AgroalDataSource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.UUID

/** A TCP connection succeeds, but card-issuance closes it before sending any response headers. */
@QuarkusTest
@QuarkusTestResource(
    PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_card_processing_it")],
)
@TestProfile(DisconnectedCardIssuanceIT.Profile::class)
@TestSecurity(user = "card-issuance-it", roles = ["ROLE_ADMIN"])
class DisconnectedCardIssuanceIT {
    @Inject
    lateinit var database: AgroalDataSource

    @ConfigProperty(name = "test.disconnected-card-id")
    lateinit var disconnectedCard: UUID

    @Test
    fun `a disconnect during lookup answers 503 without creating a decision`() {
        val key = UUID.randomUUID().toString()
        authorize(disconnectedCard, key)
            .statusCode(SERVICE_UNAVAILABLE)
            .body("reason", equalTo("ISSUER_UNAVAILABLE"))

        assertThat(authorizationCount(key)).isZero()
    }

    private fun authorizationCount(key: String) = database.connection.use { connection ->
        val sql = "SELECT COUNT(*) FROM card_authorizations WHERE idempotency_key = ?"
        connection.prepareStatement(sql).use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { rows ->
                check(rows.next())
                rows.getLong(1)
            }
        }
    }

    @Test
    fun `a disconnect during the decision after a successful lookup records a decline with no hold`() {
        val cardId = UUID.randomUUID()
        val key = UUID.randomUUID().toString()
        val id = authorize(cardId, key)
            .statusCode(CREATED)
            .body("status", equalTo("DECLINED"))
            .body("declineReason", equalTo("ISSUER_UNAVAILABLE"))
            .body("heldAmountMinorUnits", equalTo(0))
            .extract().path<String>("id")

        authorize(cardId, key)
            .statusCode(CREATED)
            .body("id", equalTo(id))
            .body("status", equalTo("DECLINED"))
        assertThat(authorizationCount(key)).isEqualTo(1L)
    }

    private fun authorize(cardId: UUID, key: String) = given()
        .contentType(ContentType.JSON)
        .header("Idempotency-Key", key)
        .body("""{"cardId":"$cardId","amountMinorUnits":1000,"currencyCode":"CZK","channel":"ONLINE"}""")
        .post("/api/v1/card-authorizations")
        .then()

    class Profile : QuarkusTestProfile {
        override fun getConfigOverrides() = mapOf(
            "openbank.outbox.dispatch-enabled" to "false",
            "quarkus.oidc-client.enabled" to "false",
        )

        override fun testResources() = listOf(QuarkusTestProfile.TestResourceEntry(LocalIssuer::class.java))
    }

    class LocalIssuer : QuarkusTestResourceLifecycleManager {
        private lateinit var http: HttpServer

        override fun start(): Map<String, String> {
            val disconnectedCard = UUID.randomUUID()
            http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            http.createContext("/api/v1/cards/") { exchange ->
                val path = exchange.requestURI.path
                val id = path.removePrefix("/api/v1/cards/").substringBefore('/')
                when {
                    exchange.requestMethod == "GET" && id == disconnectedCard.toString() -> exchange.close()
                    exchange.requestMethod == "POST" && path == "/api/v1/cards/$id/authorizations" -> exchange.close()
                    exchange.requestMethod == "GET" && path == "/api/v1/cards/$id" -> {
                        val accountId = UUID.randomUUID()
                        val partyId = UUID.randomUUID()
                        val response = """{"id":"$id","accountId":"$accountId","partyId":"$partyId"}""".toByteArray()
                        exchange.responseHeaders.add("Content-Type", "application/json")
                        exchange.sendResponseHeaders(OK, response.size.toLong())
                        exchange.responseBody.use { it.write(response) }
                    }
                    else -> exchange.sendResponseHeaders(NOT_FOUND, -1)
                }
            }
            http.start()
            return mapOf(
                "test.disconnected-card-id" to disconnectedCard.toString(),
                "quarkus.rest-client.card-issuance-api.url" to "http://127.0.0.1:${http.address.port}",
            )
        }

        override fun stop() = http.stop(0)
    }

    private companion object {
        const val OK = 200
        const val CREATED = 201
        const val NOT_FOUND = 404
        const val SERVICE_UNAVAILABLE = 503
    }
}
