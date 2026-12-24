// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.gdpr.ErasureAction
import com.openbank.libs.gdpr.ErasureItem
import com.openbank.libs.gdpr.ErasureReport
import com.openbank.libs.gdpr.ErasureReportJson
import com.openbank.libs.testing.containers.PostgresRedpandaTestResource
import com.openbank.party.application.port.out.PartyErasureRepository
import com.openbank.party.domain.model.PartyEvents
import com.openbank.party.infrastructure.kafka.ErasureOutcomeConsumer
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.quarkus.vertx.VertxContextSupport
import io.restassured.RestAssured.given
import io.restassured.response.Response
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.contains
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * #15755 over real HTTP and a real Postgres: what blocks an erasure, that it is one transaction, what is
 * left in the tables, and that a service which does not answer stays visible.
 */
@QuarkusTest
@TestProfile(PartyErasureIT.Profile::class)
@TestSecurity(user = "erasure-it", roles = ["ROLE_ADMIN", "ROLE_COMPLIANCE"])
@OidcSecurity(claims = [Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "erasure-it")])
class PartyErasureIT {

    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true
        override fun getConfigOverrides() = mapOf(
            "openbank.outbox.dispatch-enabled" to "false",
            "openbank.party.erasure.expected-services" to "openbank-party-service,$OTHER",
            "quarkus.oidc-client.enabled" to "true",
            "quarkus.oidc-client.discovery-enabled" to "false",
            "quarkus.oidc-client.token-path" to "/token",
            "quarkus.oidc-client.m2m.discovery-enabled" to "false",
            "quarkus.oidc-client.m2m.token-path" to "/token",
        )

        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaTestResource::class.java,
                mapOf("db" to "openbank_party_erasure_it"),
            ),
            QuarkusTestProfile.TestResourceEntry(Upstreams::class.java),
        )
    }

    @Inject lateinit var dataSource: DataSource

    @Inject lateinit var erasures: PartyErasureRepository

    @Inject lateinit var outcomes: ErasureOutcomeConsumer

    @Inject lateinit var objectMapper: ObjectMapper

    @BeforeEach
    fun nothingBlocks() = Upstreams.reset()

    @Test
    fun `the party, its files and payees are gone and what is kept is reported`() {
        val id = seedParty()
        erase(id).then().statusCode(204)

        assertThat(
            text(
                "SELECT concat_ws('|', legal_name, status, phone, phone_hash, tax_id, tax_id_ciphertext, " +
                    "rc_blind_index, date_of_birth, discoverable) FROM parties WHERE party_id = ?",
                id,
            ),
        ).isEqualTo("ANONYMIZED|CLOSED|f")
        assertThat(rows("party_document_files", id)).isZero()
        assertThat(rows("party_payees", id)).isZero()
        assertThat(rows("party_documents", id)).isEqualTo(1)
        assertThat(erasedEvents(id)).isEqualTo("1")

        status(id).then().statusCode(200)
            .body("complete", equalTo(false))
            .body("missing", contains(OTHER))
            .body("reports[0].items.find { it.dataset == 'party_payees' }.action", equalTo("ERASED"))
            .body(
                "reports[0].items.find { it.dataset == 'party_documents' }.action",
                equalTo("RETAINED_PENDING_DECISION"),
            )
    }

    @Test
    fun `an open account, open credit or an unfinished request blocks the erasure`() {
        val blocked = mapOf<String, () -> Unit>(
            "account" to { Upstreams.accounts = """{"data":[{"id":"${UUID.randomUUID()}","status":"ACTIVE"}]}""" },
            "loan" to { Upstreams.credit = 200 to """{"open":true}""" },
            "unfinished request" to { Upstreams.protection = 200 to """{"requestInProgress":true}""" },
        )
        blocked.forEach { (words, block) ->
            Upstreams.reset()
            block()
            val id = seedParty()
            assertThat(erase(id).then().statusCode(409).extract().path<String>("message")).contains(words)
            assertUntouched(id)
        }
    }

    @Test
    fun `credit or a hold left under a merged id blocks the erasure of the surviving party`() {
        val survivor = seedParty()
        val middle = seedParty().also { merge(it, survivor) }
        val first = seedParty().also { merge(it, middle) }

        Upstreams.creditOpenFor = first
        assertThat(erase(survivor).then().statusCode(409).extract().path<String>("message")).contains("loan")
        assertUntouched(survivor)

        Upstreams.creditOpenFor = null
        val hold = place(first).then().statusCode(201).extract().path<String>("id")
        assertThat(erase(survivor).then().statusCode(409).extract().path<String>("message")).contains("legal hold")
        assertUntouched(survivor)

        given().contentType("application/json").post("/api/v1/parties/$first/erasure-holds/$hold/release")
            .then().statusCode(200)
        erase(survivor).then().statusCode(204)
    }

    @Test
    fun `an answer that cannot be established blocks the erasure`() {
        val unknown = listOf(500 to "{}", 403 to "{}", 404 to "{}", 200 to "{}", 200 to """{"open":null}""")
        unknown.forEach { answer ->
            Upstreams.credit = answer
            val id = seedParty()
            assertThat(erase(id).statusCode).describedAs("$answer").isGreaterThanOrEqualTo(400)
            assertUntouched(id)
        }
    }

    @Test
    fun `a legal hold blocks until it is released and cannot be placed on an erased party`() {
        val id = seedParty()
        val hold = place(id).then().statusCode(201).extract().path<String>("id")
        assertThat(erase(id).then().statusCode(409).extract().path<String>("message")).contains("legal hold")
        assertUntouched(id)

        given().contentType("application/json").post("/api/v1/parties/$id/erasure-holds/$hold/release")
            .then().statusCode(200).body("releasedBy", equalTo("erasure-it"))
        erase(id).then().statusCode(204)
        place(id).then().statusCode(409)
    }

    @Test
    fun `a hold placed after the guards ran still stops the transaction`() {
        val id = seedParty()
        place(id).then().statusCode(201)
        val event = PartyEvents.erased(id, Instant.now())
        val failure = runCatching { onEventLoop { erasures.erase(id, event, emptySet()) } }.exceptionOrNull()
        assertThat(failure).hasStackTraceContaining("legal hold")
        assertUntouched(id)
    }

    @Test
    fun `an answer completes the erasure, a repeated one changes nothing and an old one does not count`() {
        val id = seedParty()
        erase(id).then().statusCode(204)
        val erasedAt = Instant.parse(status(id).path<String>("erasedAt"))

        report(id, erasedAt.minusSeconds(60))
        status(id).then().body("missing", contains(OTHER))

        repeat(2) { report(id, erasedAt) }
        status(id).then().body("complete", equalTo(true)).body("reports.size()", equalTo(2))

        report(id, erasedAt.minusSeconds(60))
        status(id).then().body("complete", equalTo(true))

        // A repeated erasure asks every service again.
        erase(id).then().statusCode(204)
        assertThat(erasedEvents(id)).isEqualTo("2")
        status(id).then().body("complete", equalTo(false)).body("missing", contains(OTHER))
    }

    @Test
    fun `an unanswered erasure and an open decision are counted per service`() {
        val before = onEventLoop { erasures.missingSince(Instant.now().plusSeconds(60)) }[OTHER] ?: 0
        val id = seedParty()
        erase(id).then().statusCode(204)
        assertThat(onEventLoop { erasures.missingSince(Instant.now().plusSeconds(60)) }[OTHER]).isEqualTo(before + 1)
        assertThat(onEventLoop { erasures.missingSince(Instant.now().minusSeconds(3600)) }).isEmpty()
        assertThat(onEventLoop { erasures.pendingDecisions() }["openbank-party-service"]).isPositive()
    }

    private fun report(id: UUID, erasedAt: Instant) {
        val items = listOf(ErasureItem("things", ErasureAction.ERASED, 1))
        val payload = ErasureReportJson.write(objectMapper, ErasureReport(OTHER, id, erasedAt, Instant.now(), items))
        onEventLoop { outcomes.consume(payload) }
    }

    private fun assertUntouched(id: UUID) {
        assertThat(text("SELECT legal_name FROM parties WHERE party_id = ?", id)).isEqualTo("Erasure Probe")
        assertThat(rows("party_document_files", id)).isEqualTo(1)
        assertThat(rows("party_payees", id)).isEqualTo(1)
        assertThat(erasedEvents(id)).isEqualTo("0")
        status(id).then().statusCode(404)
    }

    private fun erase(id: UUID): Response = given().delete("/api/v1/parties/$id")

    private fun status(id: UUID): Response = given().get("/api/v1/parties/$id/erasure")

    private fun place(id: UUID): Response = given().contentType("application/json")
        .body("""{"reason":"LITIGATION","reference":"C 12/2026"}""").post("/api/v1/parties/$id/erasure-holds")

    private fun <T> onEventLoop(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        uni(CoroutineScope(Dispatchers.Unconfined)) { block() }
    }

    private fun erasedEvents(id: UUID) =
        text("SELECT count(*) FROM party_outbox WHERE aggregate_id = ? AND event_type = 'PARTY_ERASED'", id)

    private fun rows(table: String, id: UUID): Int =
        text("SELECT count(*) FROM $table WHERE party_id = ?", id)!!.toInt()

    private fun seedParty(): UUID = UUID.randomUUID().also { id ->
        listOf(
            "INSERT INTO parties (id, party_id, party_type, legal_name, email, phone, phone_hash, tax_id, " +
                "tax_id_ciphertext, rc_blind_index, date_of_birth, discoverable) VALUES (nextval('parties_seq'), ?, " +
                "'INDIVIDUAL', 'Erasure Probe', 'probe.' || gen_random_uuid() || '@openbank.test', '+420600000002', " +
                "md5(random()::text), 'TST123456', 'vault:v1:AAAA', md5(random()::text), '1980-01-01', true)",
            "INSERT INTO party_document_files (id, party_id, document_type, mime_type, content, uploaded_at, " +
                "scan_status) VALUES (gen_random_uuid(), ?, 'PASSPORT', 'image/png', 'x', now(), 'PENDING')",
            "INSERT INTO party_payees (payee_id, party_id, name, iban, created_at) VALUES " +
                "(gen_random_uuid(), ?, 'Payee', 'CZ6508000000192000145399', now())",
            "INSERT INTO party_documents (document_id, party_id, document_type, document_number, issuing_country) " +
                "VALUES (gen_random_uuid(), ?, 'PASSPORT', 'TST000', 'CZ')",
        ).forEach { insert(it, id) }
    }

    private fun merge(id: UUID, survivor: UUID) =
        insert("UPDATE parties SET status = 'MERGED', merged_into = '$survivor' WHERE party_id = ?", id)

    private fun insert(sql: String, id: UUID) = dataSource.connection.use { c ->
        c.prepareStatement(sql).use { s ->
            s.setObject(1, id)
            s.executeUpdate()
        }
    }

    private fun text(sql: String, id: UUID): String? = dataSource.connection.use { c ->
        c.prepareStatement(sql).use { s ->
            s.setObject(1, id)
            s.executeQuery().takeIf { it.next() }?.getString(1)
        }
    }

    /** account-service, lending-service and the token endpoint. */
    class Upstreams : QuarkusTestResourceLifecycleManager {
        private lateinit var http: HttpServer

        override fun start(): Map<String, String> {
            http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            serve("/token") { 200 to """{"access_token":"t","token_type":"Bearer","expires_in":300}""" }
            serve("/api/v1/accounts") { 200 to accounts }
            serve("/api/v1/parties") { protection }
            http.createContext("/api/v1/lending/parties") { exchange ->
                val merged = creditOpenFor?.let { it.toString() in exchange.requestURI.path } ?: false
                answer(exchange, if (merged) 200 to """{"open":true}""" else credit)
            }
            http.start()
            val url = "http://127.0.0.1:${http.address.port}"
            return mapOf(
                "quarkus.rest-client.account-service.url" to url,
                "quarkus.rest-client.lending-service.url" to url,
                "quarkus.oidc-client.auth-server-url" to url,
                "quarkus.oidc-client.m2m.auth-server-url" to url,
            )
        }

        private fun serve(path: String, reply: () -> Pair<Int, String>) {
            http.createContext(path) { answer(it, reply()) }
        }

        private fun answer(exchange: HttpExchange, reply: Pair<Int, String>) {
            val body = reply.second.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(reply.first, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }

        override fun stop() = http.stop(0)

        companion object {
            @Volatile var accounts = ""

            @Volatile var protection = 0 to ""

            @Volatile var credit = 0 to ""

            @Volatile var creditOpenFor: UUID? = null

            fun reset() {
                accounts = """{"data":[],"pagination":{"hasNextPage":false}}"""
                protection = 200 to """{"requestInProgress":false}"""
                credit = 200 to """{"open":false}"""
                creditOpenFor = null
            }
        }
    }

    private companion object {
        const val OTHER = "openbank-other-service"
    }
}
