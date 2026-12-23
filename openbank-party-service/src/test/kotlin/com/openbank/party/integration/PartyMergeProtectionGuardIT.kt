// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.integration

import com.openbank.libs.testing.containers.PostgresRedpandaTestResource
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.response.Response
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.Collections
import java.util.UUID
import javax.sql.DataSource

/**
 * #19284 over real HTTP: the merge endpoint, the generated REST client with its `m2m` token, and the
 * real `parties` and `party_outbox` tables. account-service is a stub that owns no account for anyone,
 * so the account guard always permits and only the protection guard can refuse.
 */
@QuarkusTest
@TestProfile(PartyMergeProtectionGuardIT.Profile::class)
@TestSecurity(user = "merge-it", roles = ["ROLE_OPERATOR"])
@OidcSecurity(claims = [Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "merge-it")])
class PartyMergeProtectionGuardIT {

    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true

        // The assertions read the outbox row the merge wrote, not what a dispatcher did to it.
        // `%test` switches the OIDC client off at build time, which would send no token at all.
        override fun getConfigOverrides() = mapOf(
            "openbank.outbox.dispatch-enabled" to "false",
            "quarkus.oidc-client.enabled" to "true",
            "quarkus.oidc-client.discovery-enabled" to "false",
            "quarkus.oidc-client.token-path" to "/token",
            "quarkus.oidc-client.m2m.discovery-enabled" to "false",
            "quarkus.oidc-client.m2m.token-path" to "/token",
        )

        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaTestResource::class.java,
                mapOf("db" to "openbank_party_merge_guard_it"),
            ),
            QuarkusTestProfile.TestResourceEntry(AccountServiceStub::class.java),
        )
    }

    @Inject
    lateinit var dataSource: DataSource

    @Test
    fun `a party with a request in progress is not merged`() {
        val (source, response) = merge(200, """{"protected":false,"status":"READY","requestInProgress":true}""")

        response.then().statusCode(409)
        assertThat(response.jsonPath().getString("message")).contains("unfinished request")
        assertNotMerged(source)
        assertThat(AccountServiceStub.protectionCalls).contains("$source as Bearer $PARTY_TOKEN")
    }

    @Test
    fun `a request behind an established one still blocks the merge`() {
        val (source, response) = merge(200, """{"protected":true,"status":"ESTABLISHED","requestInProgress":true}""")
        response.then().statusCode(409)
        assertNotMerged(source)
    }

    @Test
    fun `a status that cannot be read blocks the merge`() {
        val unknown = listOf(
            500 to """{"code":"INTERNAL_ERROR"}""",
            503 to """{"code":"POLICY_DECISION_POINT_UNAVAILABLE"}""",
            403 to "{}",
            // a missing route, e.g. an account-service release without this read
            404 to """{"code":"RESOURCE_NOT_FOUND"}""",
            404 to "",
            // an account-service release that does not report the field yet
            200 to """{"protected":false,"status":"READY"}""",
            200 to """{"protected":false,"status":"READY","requestInProgress":null}""",
            200 to "",
        )
        unknown.forEach { (status, body) ->
            val (source, response) = merge(status, body)
            assertThat(response.statusCode).describedAs("$status $body").isGreaterThanOrEqualTo(400)
            assertNotMerged(source)
        }
    }

    @Test
    fun `a party with nothing in progress is merged`() {
        val clear = listOf(
            200 to """{"protected":false,"status":null,"requestInProgress":false}""",
            404 to """{"code":"PROTECTION_PARTY_NOT_FOUND"}""",
        )
        clear.forEach { (status, body) ->
            val (source, response) = merge(status, body)
            response.then().statusCode(200)
            assertThat(text("SELECT status FROM parties WHERE party_id = ?", source)).isEqualTo("MERGED")
            assertThat(mergedEvents(source)).isEqualTo("1")
        }
    }

    private fun merge(status: Int, body: String): Pair<UUID, Response> {
        val source = seedParty()
        AccountServiceStub.answer = status to body
        val response = given().contentType("application/json")
            .body("""{"mergedIntoPartyId":"${seedParty()}","reason":"duplicate identity"}""")
            .post("/api/v1/parties/$source/merge")
        return source to response
    }

    private fun assertNotMerged(source: UUID) {
        assertThat(text("SELECT status FROM parties WHERE party_id = ?", source)).isNotEqualTo("MERGED")
        assertThat(mergedEvents(source)).isEqualTo("0")
    }

    private fun mergedEvents(party: UUID) =
        text("SELECT count(*) FROM party_outbox WHERE aggregate_id = ? AND event_type = 'PARTY_MERGED'", party)

    private fun seedParty(): UUID = UUID.randomUUID().also { id ->
        dataSource.connection.use { c ->
            c.prepareStatement(
                "INSERT INTO parties (id, party_id, party_type, legal_name, email) " +
                    "VALUES (nextval('parties_seq'), ?, 'INDIVIDUAL', 'Merge Guard', ?)",
            ).use { s ->
                s.setObject(1, id)
                s.setString(2, "merge.guard.$id@openbank.test")
                s.executeUpdate()
            }
        }
    }

    private fun text(sql: String, id: UUID): String? = dataSource.connection.use { connection ->
        connection.prepareStatement(sql).use { statement -> readFirst(statement, id) }
    }

    private fun readFirst(statement: java.sql.PreparedStatement, id: UUID): String? {
        statement.setObject(1, id)
        return statement.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
    }

    /** account-service and the token endpoint. Static state: the class loads in the test's class loader. */
    class AccountServiceStub : QuarkusTestResourceLifecycleManager {
        private lateinit var http: HttpServer

        override fun start(): Map<String, String> {
            http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            respond("/token") { 200 to """{"access_token":"$PARTY_TOKEN","token_type":"Bearer","expires_in":300}""" }
            respond("/api/v1/accounts") { 200 to """{"data":[],"pagination":{"hasNextPage":false}}""" }
            http.createContext("/api/v1/parties") { ex ->
                val party = ex.requestURI.path.removePrefix("/api/v1/parties/").removeSuffix("/protection")
                protectionCalls += "$party as ${ex.requestHeaders.getFirst("Authorization")}"
                send(ex, answer)
            }
            http.start()
            val url = "http://127.0.0.1:${http.address.port}"
            return mapOf(
                "quarkus.rest-client.account-service.url" to url,
                "quarkus.oidc-client.auth-server-url" to url,
                "quarkus.oidc-client.m2m.auth-server-url" to url,
            )
        }

        private fun respond(path: String, reply: () -> Pair<Int, String>) {
            http.createContext(path) { send(it, reply()) }
        }

        private fun send(ex: com.sun.net.httpserver.HttpExchange, reply: Pair<Int, String>) {
            val bytes = reply.second.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(reply.first, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        override fun stop() = http.stop(0)

        companion object {
            @Volatile
            var answer: Pair<Int, String> = 500 to ""
            val protectionCalls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        }
    }

    private companion object {
        const val PARTY_TOKEN = "party-m2m-token"
    }
}
