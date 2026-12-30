// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.cardprocessing.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import com.sun.net.httpserver.HttpExchange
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
import org.hamcrest.Matchers.greaterThan
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Leave card issuance healthy. A token failure must stop the real outbound filter before even the lookup. */
@QuarkusTest
@QuarkusTestResource(
    PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_card_processing_it")],
)
@TestProfile(CardIssuerTokenRecoveryIT.Profile::class)
@TestSecurity(user = "card-issuer-it", roles = ["ROLE_ADMIN"])
class CardIssuerTokenRecoveryIT {
    @Inject
    lateinit var database: AgroalDataSource

    @ConfigProperty(name = "quarkus.rest-client.card-issuance-api.url")
    lateinit var issuer: String

    @Test
    fun `a failed token request reaches no card endpoint and commits nothing until a fresh retry succeeds`() {
        val cardId = UUID.randomUUID()
        val key = UUID.randomUUID().toString()
        val before = counts(key)

        authorize(cardId, key).statusCode(UNAVAILABLE).body("reason", equalTo("ISSUER_UNAVAILABLE"))
        given().get("$issuer/__calls").then().body("tokens", greaterThan(0)).body("cards", equalTo(0))
        assertThat(counts(key)).isEqualTo(before)

        // Same URL, client, card and key. Only the local token endpoint recovers.
        given().post("$issuer/__recover").then().statusCode(OK)
        val approved = authorize(cardId, key).statusCode(CREATED).body("status", equalTo("APPROVED"))
            .extract().path<String>("id")
        val afterRecovery = Counts(1, before.authorizations + 1, before.events + 1)
        given().get("$issuer/__calls").then().body("cards", equalTo(2))
        assertThat(counts(key)).isEqualTo(afterRecovery)

        // A replay returns the persisted approval before any issuer lookup or second decision.
        authorize(cardId, key).statusCode(CREATED).body("id", equalTo(approved)).body("status", equalTo("APPROVED"))
        given().get("$issuer/__calls").then().body("cards", equalTo(2))
        assertThat(counts(key)).isEqualTo(afterRecovery)
    }

    private fun authorize(cardId: UUID, key: String) = given()
        .contentType(ContentType.JSON)
        .header("Idempotency-Key", key)
        .body("""{"cardId":"$cardId","amountMinorUnits":1000,"currencyCode":"CZK","channel":"ONLINE"}""")
        .post("/api/v1/card-authorizations")
        .then()

    private data class Counts(val matching: Long, val authorizations: Long, val events: Long)

    // Independent JDBC read after HTTP completion. Counting the whole isolated outbox also catches orphan events.
    private fun counts(key: String): Counts = database.connection.use { connection ->
        connection.prepareStatement(
            """
            SELECT COUNT(*) FILTER (WHERE idempotency_key = ?), COUNT(*), (SELECT COUNT(*) FROM card_outbox)
            FROM card_authorizations
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { rows ->
                check(rows.next())
                Counts(rows.getLong(1), rows.getLong(2), rows.getLong(3))
            }
        }
    }

    class Profile : QuarkusTestProfile {
        override fun getConfigOverrides() = mapOf(
            "openbank.outbox.dispatch-enabled" to "false",
            "quarkus.oidc-client.enabled" to "true",
            "quarkus.oidc-client.card-issuer.enabled" to "true",
            "quarkus.oidc-client.card-issuer.discovery-enabled" to "false",
            "quarkus.oidc-client.card-issuer.token-path" to "/token",
            "quarkus.oidc-client.card-issuer.early-tokens-acquisition" to "false",
        )

        override fun testResources() = listOf(QuarkusTestProfile.TestResourceEntry(LocalIssuer::class.java))
    }

    class LocalIssuer : QuarkusTestResourceLifecycleManager {
        private lateinit var http: HttpServer

        override fun start(): Map<String, String> {
            val recovered = AtomicBoolean()
            val tokens = AtomicInteger()
            val cards = AtomicInteger()
            http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            http.createContext("/token") {
                tokens.incrementAndGet()
                if (recovered.get()) {
                    it.reply(OK, """{"access_token":"$TOKEN","token_type":"Bearer","expires_in":300}""")
                } else {
                    it.reply(UNAVAILABLE, """{"error":"temporarily_unavailable"}""")
                }
            }
            http.createContext("/__recover") {
                recovered.set(true)
                it.reply(OK, "{}")
            }
            http.createContext("/__calls") { it.reply(OK, """{"tokens":${tokens.get()},"cards":${cards.get()}}""") }
            http.createContext("/") {
                cards.incrementAndGet()
                it.serveCard()
            }
            http.start()
            val url = "http://127.0.0.1:${http.address.port}"
            return mapOf(
                "quarkus.oidc-client.card-issuer.auth-server-url" to url,
                "quarkus.rest-client.card-issuance-api.url" to url,
            )
        }

        override fun stop() = http.stop(0)

        private fun HttpExchange.serveCard() {
            val path = requestURI.path
            val card = path.removePrefix("/api/v1/cards/").substringBefore('/')
            when {
                requestHeaders.getFirst("Authorization") != "Bearer $TOKEN" -> reply(UNAUTHORIZED, "{}")
                requestMethod == "GET" && path == "/api/v1/cards/$card" ->
                    reply(OK, """{"id":"$card","accountId":"${UUID.randomUUID()}","partyId":"${UUID.randomUUID()}"}""")

                requestMethod == "POST" && path == "/api/v1/cards/$card/authorizations" ->
                    reply(OK, """{"approved":true,"declineReason":null,"category":"GROCERIES"}""")

                else -> reply(NOT_FOUND, "{}")
            }
        }

        private fun HttpExchange.reply(status: Int, body: String) {
            val bytes = body.toByteArray()
            responseHeaders.add("Content-Type", "application/json")
            sendResponseHeaders(status, bytes.size.toLong())
            responseBody.use { it.write(bytes) }
        }
    }

    private companion object {
        const val OK = 200
        const val CREATED = 201
        const val UNAUTHORIZED = 401
        const val NOT_FOUND = 404
        const val UNAVAILABLE = 503
        const val TOKEN = "synthetic-issuer-fixture"
    }
}
