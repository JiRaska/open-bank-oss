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
import com.openbank.libs.vertx.runOnSafeVertxContext
import com.openbank.party.application.port.`in`.MergePartyCommand
import com.openbank.party.application.port.`in`.PartyUseCase
import com.openbank.party.application.port.out.MarketingConsentTracking
import com.openbank.party.application.port.out.MarketingConsentTrackingRepository
import com.openbank.party.application.port.out.PartyDocumentFileRepository
import com.openbank.party.application.port.out.PartyDocumentRepository
import com.openbank.party.application.port.out.PartyErasureRepository
import com.openbank.party.application.port.out.PartyPayeeRepository
import com.openbank.party.domain.model.DocumentType
import com.openbank.party.domain.model.ErasedPartyException
import com.openbank.party.domain.model.PartyDocument
import com.openbank.party.domain.model.PartyDocumentFile
import com.openbank.party.domain.model.PartyEvents
import com.openbank.party.domain.model.Payee
import com.openbank.party.infrastructure.kafka.ErasureOutcomeConsumer
import com.openbank.party.infrastructure.kafka.MarketingConsentEventConsumer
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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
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

    @Inject lateinit var parties: PartyUseCase

    @Inject lateinit var outcomes: ErasureOutcomeConsumer

    @Inject lateinit var consents: MarketingConsentEventConsumer

    @Inject lateinit var tracking: MarketingConsentTrackingRepository

    @Inject lateinit var payees: PartyPayeeRepository

    @Inject lateinit var files: PartyDocumentFileRepository

    @Inject lateinit var documents: PartyDocumentRepository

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
    fun `credit or a hold under any id of a merged person blocks the erasure of every id`() {
        val people = chain()
        val (survivor, _, first) = people
        val sibling = people.last()
        people.forEach { requested ->
            Upstreams.creditOpenFor = (people - requested).last()
            assertThat(erase(requested).then().statusCode(409).extract().path<String>("message")).contains("loan")
        }
        Upstreams.creditOpenFor = null

        listOf(survivor to first, first to survivor, first to sibling).forEach { (requested, held) ->
            val hold = place(held).then().statusCode(201).extract().path<String>("id")
            assertThat(erase(requested).then().statusCode(409).extract().path<String>("message")).contains("legal hold")
            given().contentType("application/json").post("/api/v1/parties/$held/erasure-holds/$hold/release")
                .then().statusCode(200)
        }
        people.forEach(::assertUntouched)
    }

    @Test
    fun `every id of a chained merge is erased with its own event, and a repeated request does it again`() {
        val people = chain()
        val (survivor, middle) = people
        repeat(2) { round ->
            erase(if (round == 0) middle else survivor).then().statusCode(204)
            people.forEach { id ->
                assertThat(text("SELECT legal_name FROM parties WHERE party_id = ?", id)).isEqualTo("ANONYMIZED")
                assertThat(rows("party_document_files", id) + rows("party_payees", id)).isZero()
                assertThat(rows("party_erasure_requests", id)).isEqualTo(1)
                assertThat(erasedEvents(id)).isEqualTo("${round + 1}")
            }
        }
    }

    @Test
    fun `an erasure is complete only when every id of the merge is answered for`() {
        val people = chain()
        val survivor = people.first()
        erase(survivor).then().statusCode(204)
        val erasedAt = Instant.parse(status(survivor).path<String>("erasedAt"))
        people.dropLast(1).forEach { report(it, erasedAt) }
        status(survivor).then().body("missing.size()", equalTo(0)).body("complete", equalTo(false))
            .body("mergedParties.find { it.partyId == '${people.last()}' }.missing", contains(OTHER))

        report(people.last(), erasedAt)
        status(survivor).then().body("complete", equalTo(true))
    }

    @Test
    fun `a hold on another id stops the transaction although the guards let it pass`() {
        val people = chain()
        people.forEach { held ->
            val hold = place(held).then().statusCode(201).extract().path<String>("id")
            assertThat(eraseDirectly(people)).hasStackTraceContaining("legal hold")
            people.forEach(::assertUntouched)
            given().contentType("application/json").post("/api/v1/parties/$held/erasure-holds/$hold/release")
        }
    }

    @Test
    fun `ids that changed after the guards ran stop the transaction`() {
        val people = chain()
        assertThat(eraseDirectly(people.dropLast(1))).hasStackTraceContaining("merged with another one")
        people.forEach(::assertUntouched)
    }

    @Test
    fun `a hold that is being placed on another id is waited for`() {
        val people = chain()
        val failure = whileLocked(
            people.last(),
            "INSERT INTO party_erasure_holds (hold_id, party_id, reason, reference, placed_by, placed_at) " +
                "VALUES (gen_random_uuid(), ?, 'LITIGATION', 'C 1/2026', 'it', now())",
        ) { eraseDirectly(people) }
        assertThat(failure).hasStackTraceContaining("legal hold")
        people.forEach(::assertUntouched)
    }

    @Test
    fun `a merge into a party that is being erased is refused`() {
        val survivor = seedParty()
        val duplicate = seedParty()
        val command = MergePartyCommand(duplicate, survivor, "duplicate identity", "it")
        val failure = whileLocked(survivor, "UPDATE parties SET status = 'CLOSED' WHERE party_id = ?") {
            runCatching { runOnSafeVertxContext { parties.mergeParty(command) } }.exceptionOrNull()
        }
        assertThat(failure).hasStackTraceContaining("changed to CLOSED")
        assertThat(text("SELECT merged_into FROM parties WHERE party_id = ?", duplicate)).isNull()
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
        assertThat(eraseDirectly(listOf(id))).hasStackTraceContaining("legal hold")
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

    @Test
    fun `nothing that arrives for an erased party is stored`() {
        val erased = seedParty().also { erase(it).then().statusCode(204) }
        val other = seedParty()
        val before = LATE_TABLES.map { rows(it, erased) }

        lateWrites(erased).forEach { (name, write) ->
            assertThat(write()).describedAs(name).isInstanceOf(ErasedPartyException::class.java)
        }
        given().contentType("application/json").body("""{"phone":"+420600000009"}""")
            .patch("/api/v1/parties/$erased").then().statusCode(409)

        assertThat(LATE_TABLES.map { rows(it, erased) }).isEqualTo(before)
        assertThat(text("SELECT phone FROM parties WHERE party_id = ?", erased)).isNull()
        // The positive control: the same writes work for a party that is not erased.
        lateWrites(other).forEach { (name, write) -> assertThat(write()).describedAs(name).isNull() }
        assertThat(rows("party_payees", other)).isEqualTo(2)
    }

    @Test
    fun `a write that meets a running erasure waits for it and is refused`() {
        lateWrites(UUID.randomUUID()).keys.forEach { name ->
            val party = seedParty()
            val before = LATE_TABLES.map { rows(it, party) }
            val refusal = whileLocked(
                party,
                "UPDATE parties SET status = 'CLOSED' WHERE party_id = ?",
            ) { lateWrites(party).getValue(name)() }

            assertThat(refusal).describedAs(name).isInstanceOf(ErasedPartyException::class.java)
            assertThat(LATE_TABLES.map { rows(it, party) }).describedAs(name).isEqualTo(before)
        }
    }

    @Test
    fun `a late marketing consent of an erased party is acked and leaves no row`() {
        val erased = seedParty().also { erase(it).then().statusCode(204) }
        val other = seedParty()
        listOf(erased, other).forEach { party ->
            onEventLoop {
                consents.consume(
                    """{"eventType":"ConsentGranted","granteeId":"party-service:marketing-comms",
                        "partyId":"$party","aggregateId":"${UUID.randomUUID()}",
                        "occurredAt":"2026-01-01T00:00:00Z"}""",
                )
            }
        }
        assertThat(rows("party_marketing_consent", erased)).isZero()
        assertThat(rows("party_marketing_consent", other)).isOne()
        assertThat(Upstreams.revocations).singleElement().asString().contains("partyId=$erased")
    }

    @Test
    fun `a party erased before requests were recorded is recognised by its status`() {
        val id = seedParty()
        insert(
            "UPDATE parties SET legal_name = 'ANONYMIZED', email = 'erased-' || gen_random_uuid() || " +
                "'@erased.invalid', phone = NULL, tax_id = NULL, status = 'CLOSED' WHERE party_id = ?",
            id,
        )

        lateWrites(id).forEach { (name, write) ->
            assertThat(write()).describedAs(name).isInstanceOf(ErasedPartyException::class.java)
        }
        given().contentType("application/json").body("""{"marketingConsent":true}""")
            .patch("/api/v1/parties/$id/consent").then().statusCode(409)
        place(id).then().statusCode(409)
        // The refusals record nothing that would start an erasure.
        assertThat(rows("party_erasure_requests", id)).isZero()
        assertThat(erasedEvents(id)).isEqualTo("0")
    }

    private fun lateWrites(id: UUID): Map<String, () -> Throwable?> {
        val now = Instant.now()
        val payee = Payee(UUID.randomUUID(), id, "Late", "CZ9455000000001011038930", null, now)
        val file = PartyDocumentFile(
            id = UUID.randomUUID(),
            partyId = id,
            documentType = DocumentType.PASSPORT,
            fileName = null,
            mimeType = "image/png",
            content = byteArrayOf(1),
            uploadedAt = now,
        )
        val document = PartyDocument(UUID.randomUUID(), id, DocumentType.PASSPORT, "TST001", "CZ", null, null, now)
        val consent = MarketingConsentTracking(id, UUID.randomUUID(), now)
        return mapOf<String, suspend () -> Unit>(
            "payee" to { payees.save(payee) },
            "file" to { files.save(file) },
            "document" to { documents.save(document) },
            "consent" to { tracking.upsert(consent) },
        ).mapValues { (_, write) -> { runCatching { onEventLoop { write() } }.exceptionOrNull() } }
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

    /** The survivor, a party merged into it, one merged into that one, and a second one merged into the survivor. */
    private fun chain(): List<UUID> {
        val survivor = seedParty()
        val middle = seedParty()
        val first = seedParty().also { merge(it, middle) }
        merge(middle, survivor)
        return listOf(survivor, middle, first, seedParty().also { merge(it, survivor) })
    }

    /** Past the guards: only what the transaction itself checks. */
    private fun eraseDirectly(ids: List<UUID>): Throwable? = runCatching {
        val at = Instant.now()
        onEventLoop { erasures.erase(ids.map { PartyEvents.erased(it, at) }, emptySet()) }
    }.exceptionOrNull()

    /** Runs [action] while another transaction holds the row of [id], and commits [change] once it waits. */
    private fun whileLocked(id: UUID, change: String, action: () -> Throwable?): Throwable? =
        dataSource.connection.use { other ->
            other.autoCommit = false
            other.prepareStatement("SELECT 1 FROM parties WHERE party_id = ? FOR UPDATE").use {
                it.setObject(1, id)
                it.executeQuery()
            }
            val running = CompletableFuture.supplyAsync(action)
            val giveUp = Instant.now().plusSeconds(20)
            while (!waiting() && !running.isDone && Instant.now().isBefore(giveUp)) Thread.sleep(50)
            assertThat(waiting()).isTrue()
            assertThat(running).describedAs("it has to wait for the row").isNotDone()
            other.prepareStatement(change).use {
                it.setObject(1, id)
                it.executeUpdate()
            }
            other.commit()
            running.get(20, TimeUnit.SECONDS)
        }

    private fun waiting(): Boolean = dataSource.connection.use { c ->
        c.createStatement().executeQuery(
            "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'",
        ).let { it.next() && it.getInt(1) > 0 }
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
            http.createContext("/api/v1/consents") { exchange ->
                revocations += exchange.requestURI.toString()
                answer(exchange, 200 to """{"id":"${UUID.randomUUID()}","status":"REVOKED"}""")
            }
            http.createContext("/api/v1/lending/parties") { exchange ->
                val merged = creditOpenFor?.let { it.toString() in exchange.requestURI.path } ?: false
                answer(exchange, if (merged) 200 to """{"open":true}""" else credit)
            }
            http.start()
            val url = "http://127.0.0.1:${http.address.port}"
            return mapOf(
                "quarkus.rest-client.account-service.url" to url,
                "quarkus.rest-client.lending-service.url" to url,
                "quarkus.rest-client.consent-service.url" to url,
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

            val revocations = CopyOnWriteArrayList<String>()

            fun reset() {
                revocations.clear()
                accounts = """{"data":[],"pagination":{"hasNextPage":false}}"""
                protection = 200 to """{"requestInProgress":false}"""
                credit = 200 to """{"open":false}"""
                creditOpenFor = null
            }
        }
    }

    private companion object {
        const val OTHER = "openbank-other-service"
        val LATE_TABLES =
            listOf("party_payees", "party_document_files", "party_documents", "party_marketing_consent")
    }
}
