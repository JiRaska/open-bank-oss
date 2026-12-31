// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.client

import com.openbank.factoring.infrastructure.rest.FactoringPostgresResource
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import jakarta.ws.rs.WebApplicationException
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.UUID

/** The real client over real HTTP: what reaches the ledger, and what we keep of its refusal. */
@QuarkusTest
@QuarkusTestResource(FactoringPostgresResource::class)
@TestProfile(FactoringLedgerHttpIT.Profile::class)
class FactoringLedgerHttpIT {
    @Inject
    @RestClient
    lateinit var ledger: FactoringLedgerClient

    @Test
    fun `a journal uses the dedicated factoring route with synthetic marker and service token`() {
        // The stub answers 403 without the marker and 401 without the token.
        val response = post("accepted")

        assertEquals("POSTED", response.status)
    }

    @Test
    fun `a refusal keeps the status and code of the ledger but not its message`() {
        val error = assertThrows(WebApplicationException::class.java) { post("refused") }

        assertEquals("LEDGER_REFUSED:409:ACCOUNTING_DAY_CLOSED", refusalReason(error, "LEDGER"))
    }

    private fun post(key: String) = ledger.postJournal(
        FactoringJournalRequest(
            key,
            TRANSACTION,
            "2026-12-18",
            "2026-12-18",
            "test",
            TRANSACTION,
            emptyList(),
            FactoringJournalOrigin("OTHER", TRANSACTION),
        ),
    ).await().atMost(Duration.ofSeconds(10))

    class Profile : QuarkusTestProfile {
        override fun getConfigOverrides() = mapOf(
            // LedgerStub serves the token and journal endpoints. Keep the real OIDC client and filter active.
            "quarkus.keycloak.devservices.enabled" to "false",
            "quarkus.oidc-client.enabled" to "true",
            "quarkus.oidc-client.m2m.discovery-enabled" to "false",
            "quarkus.oidc-client.m2m.token-path" to "/token",
        )
        override fun testResources() = listOf(QuarkusTestProfile.TestResourceEntry(LedgerStub::class.java))
    }

    class LedgerStub : QuarkusTestResourceLifecycleManager {
        private lateinit var server: HttpServer

        override fun start(): Map<String, String> {
            server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
            server.createContext("/token") {
                it.answer(200, """{"access_token":"$TOKEN","token_type":"Bearer","expires_in":300}""")
            }
            server.createContext("/") { it.journal() }
            server.start()
            val url = "http://${server.address.address.hostAddress}:${server.address.port}"
            return mapOf(
                "quarkus.oidc-client.m2m.auth-server-url" to url,
                "quarkus.rest-client.ledger-service.url" to url,
            )
        }

        override fun stop() = server.stop(0)

        private fun HttpExchange.journal() = when {
            // HttpServer uses prefix matching. A generic journal must fail this contract.
            requestMethod != "POST" || requestURI.toASCIIString() != "/api/v1/journals/factoring" -> answer(404, "{}")
            requestHeaders.getFirst("Authorization") != "Bearer $TOKEN" -> answer(401, "{}")
            requestHeaders.getFirst("x-openbank-synthetic") != "true" -> answer(403, "{}")
            requestBody.readAllBytes().decodeToString().contains("refused") ->
                answer(409, """{"code":"ACCOUNTING_DAY_CLOSED","message":"internal detail"}""")
            else -> answer(201, """{"id":"$TRANSACTION","transactionId":"$TRANSACTION","status":"POSTED"}""")
        }

        private fun HttpExchange.answer(status: Int, body: String) {
            responseHeaders.add("Content-Type", "application/json")
            sendResponseHeaders(status, body.length.toLong())
            responseBody.use { it.write(body.toByteArray()) }
        }
    }

    private companion object {
        const val TOKEN = "stub-token"
        val TRANSACTION: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
    }
}
