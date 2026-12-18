// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.integration

import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.openbank.transaction.it.PostgresRedpandaTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured
import io.restassured.response.Response
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * ADR-0392 record-only against a real Postgres (V22 + V26 triggers on the partitioned table) and a
 * WireMock ledger, driven through the real REST route with OIDC claims, the only way the producer
 * identity (`azp` + `preferred_username`) reaches the resource. Rows are asserted over plain JDBC.
 */
@QuarkusTest
@QuarkusTestResource(PostgresRedpandaTestResource::class)
@QuarkusTestResource(LedgerWireMockResource::class)
class RecordOnlyTransactionIT {

    @Inject
    lateinit var dataSource: DataSource

    @Test
    @TestSecurity(user = "service-account-openbank-interest", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "interest-sa"),
            Claim(key = "azp", value = "openbank-interest"),
            Claim(key = "preferred_username", value = "service-account-openbank-interest"),
        ],
    )
    fun `interest records once, stored immutably, with no journal POST`() {
        val (tx, journal, pocket) = Triple(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
        stubJournal(journal, tx, pocket)
        val posts = postCount()

        val first = record(tx, journal, pocket, "INTEREST")
        assertThat(first.statusCode).isEqualTo(201)
        assertThat(record(tx, journal, pocket, "INTEREST").statusCode).isEqualTo(200)

        assertThat(rows(tx)).isEqualTo(1)
        assertThat(column(tx, "record_only_producer")).isEqualTo("INTEREST")
        assertThat(column(tx, "ledger_journal_id")).isEqualTo(journal.toString())
        assertThat(column(tx, "status")).isEqualTo("COMPLETED")
        assertThat(column(tx, "booking_date")).isEqualTo(ENTRY_DATE)
        assertThat(column(tx, "idempotency_key")).isEqualTo("record-only:interest:$tx")
        assertThat(claimProducer(tx)).isEqualTo("INTEREST")
        assertThat(column(tx, "synthetic")).isEqualTo("false")
        assertThat(completedEventTaint(tx)).containsExactly(false)
        assertThat(postCount()).isEqualTo(posts)

        // V26 immutability: neither the parent nor the partition accepts a re-attribution.
        listOf("transactions", "transactions_2026").forEach { table ->
            assertThatThrownBy { update("update $table set record_only_producer = 'BILLING' where id = '$tx'") }
                .isInstanceOf(SQLException::class.java).hasMessageContaining("immutable")
        }
        assertThat(column(tx, "record_only_producer")).isEqualTo("INTEREST")
    }

    @Test
    @TestSecurity(user = "service-account-openbank-interest", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "interest-sa"),
            Claim(key = "azp", value = "openbank-interest"),
            Claim(key = "preferred_username", value = "service-account-openbank-interest"),
        ],
    )
    fun `a synthetic ledger fact taints the record-only transaction and its single completed event`() {
        val (tx, journal, pocket) = Triple(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
        stubJournal(journal, tx, pocket, syntheticField = ",\"synthetic\":true")

        assertThat(record(tx, journal, pocket, "INTEREST").statusCode).isEqualTo(201)
        assertThat(record(tx, journal, pocket, "INTEREST").statusCode).isEqualTo(200)

        assertThat(rows(tx)).isEqualTo(1)
        assertThat(column(tx, "synthetic")).isEqualTo("true")
        assertThat(completedEventTaint(tx)).containsExactly(true)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-interest", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "interest-sa"),
            Claim(key = "azp", value = "openbank-interest"),
            Claim(key = "preferred_username", value = "service-account-openbank-interest"),
        ],
    )
    fun `unknown ledger classification refuses the journal until it can be verified`() {
        val (tx, journal, pocket) = Triple(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
        listOf("", ",\"synthetic\":null").forEach { marker ->
            stubJournal(journal, tx, pocket, syntheticField = marker)
            assertThat(record(tx, journal, pocket, "INTEREST").statusCode).isEqualTo(503)
            assertThat(rows(tx)).isZero()
            assertThat(completedEventTaint(tx)).isEmpty()
        }

        stubJournal(journal, tx, pocket, syntheticField = ",\"synthetic\":true")
        assertThat(record(tx, journal, pocket, "INTEREST").statusCode).isEqualTo(201)
        assertThat(completedEventTaint(tx)).containsExactly(true)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-interest", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "interest-sa"),
            Claim(key = "azp", value = "openbank-interest"),
            Claim(key = "preferred_username", value = "service-account-openbank-interest"),
        ],
    )
    fun `a response with another journal id cannot authorize recording`() {
        val (tx, journal, pocket) = Triple(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
        stubJournal(journal, tx, pocket, responseJournal = UUID.randomUUID())

        assertThat(record(tx, journal, pocket, "INTEREST").statusCode).isEqualTo(422)
        assertThat(rows(tx)).isZero()
        assertThat(completedEventTaint(tx)).isEmpty()
    }

    @Test
    @TestSecurity(user = "service-account-openbank-billing", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "billing-sa"),
            Claim(key = "azp", value = "openbank-billing"),
            Claim(key = "preferred_username", value = "service-account-openbank-billing"),
        ],
    )
    fun `a second producer reusing an id is 409 producer_conflict and the row is unchanged`() {
        val (tx, journal, pocket) = Triple(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
        seedRecordedByInterest(tx, journal, pocket)
        stubJournal(journal, tx, pocket)

        val refusal = record(tx, journal, pocket, "FEE")

        assertThat(refusal.statusCode).isEqualTo(409)
        assertThat(refusal.jsonPath().getString("code")).isEqualTo("RECORD_ONLY_PRODUCER_CONFLICT")
        assertThat(rows(tx)).isEqualTo(1)
        assertThat(column(tx, "record_only_producer")).isEqualTo("INTEREST")
        assertThat(claimProducer(tx)).isEqualTo("INTEREST")
    }

    @Test
    @TestSecurity(user = "service-account-openbank-factoring", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "factoring-sa"),
            Claim(key = "azp", value = "openbank-factoring"),
            Claim(key = "preferred_username", value = "service-account-openbank-factoring"),
        ],
    )
    fun `factoring records only its own synthetic journal on a configured pocket, with no origin grace`() {
        val (tx, journal) = UUID.randomUUID() to UUID.randomUUID()
        val pocket = UUID.fromString(LedgerWireMockResource.FACTORING_POCKET)
        val synthetic = ",\"synthetic\":true"
        val own = ",\"origin\":{\"kind\":\"OTHER\",\"submitter\":\"service-account-openbank-factoring\"}"
        val other = ",\"origin\":{\"kind\":\"OTHER\",\"submitter\":\"service-account-openbank-billing\"}"
        listOf(
            synthetic to "RECORD_ONLY_JOURNAL_NOT_OWNED",
            "$synthetic$other" to "RECORD_ONLY_JOURNAL_NOT_OWNED",
            ",\"synthetic\":false$own" to "RECORD_ONLY_LEDGER_MISMATCH",
        ).forEach { (fields, code) ->
            stubJournal(journal, tx, pocket, syntheticField = fields)
            val refusal = record(tx, journal, pocket, "CREDIT")
            assertThat(refusal.statusCode).isEqualTo(422)
            assertThat(refusal.jsonPath().getString("code")).isEqualTo(code)
            assertThat(rows(tx)).isZero()
        }

        val unlisted = UUID.randomUUID()
        stubJournal(journal, tx, unlisted, syntheticField = "$synthetic$own")
        val refusal = record(tx, journal, unlisted, "CREDIT")
        assertThat(refusal.statusCode).isEqualTo(422)
        assertThat(refusal.jsonPath().getString("code")).isEqualTo("RECORD_ONLY_TYPE_NOT_ALLOWED")
        assertThat(rows(tx)).isZero()

        stubJournal(journal, tx, pocket, syntheticField = "$synthetic$own")
        assertThat(record(tx, journal, pocket, "CREDIT").statusCode).isEqualTo(201)

        assertThat(rows(tx)).isEqualTo(1)
        assertThat(column(tx, "record_only_producer")).isEqualTo("FACTORING")
        assertThat(column(tx, "ledger_journal_id")).isEqualTo(journal.toString())
        assertThat(column(tx, "synthetic")).isEqualTo("true")
    }

    @Test
    @TestSecurity(user = "service-account-openbank-interest", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "interest-sa"),
            Claim(key = "azp", value = "openbank-interest"),
            Claim(key = "preferred_username", value = "service-account-openbank-interest"),
        ],
    )
    fun `concurrent identical calls from one producer record one row and none is refused`() {
        val (tx, journal, pocket) = Triple(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
        stubJournal(journal, tx, pocket)
        val pool = Executors.newFixedThreadPool(CONTENDERS)
        val start = CountDownLatch(1)
        try {
            val calls = (1..CONTENDERS).map {
                pool.submit<Int> {
                    start.await()
                    record(tx, journal, pocket, "INTEREST").statusCode
                }
            }
            start.countDown()
            val statuses = calls.map { it.get(60, TimeUnit.SECONDS) }
            // The losers trip the V26 id claim first (trigger name order); each must be a replay.
            assertThat(statuses).containsOnly(200, 201)
            assertThat(statuses.count { it == 201 }).isEqualTo(1)
        } finally {
            pool.shutdownNow()
        }
        assertThat(rows(tx)).isEqualTo(1)
    }

    @Test
    fun `the cross-producer id claim fires on a direct partition insert`() {
        val (tx, journal, pocket) = Triple(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
        seedRecordedByInterest(tx, journal, pocket)
        assertThatThrownBy {
            insertRecorded(tx, journal, pocket, "BILLING", "transactions_2026", "record-only:billing:$tx")
        }
            .isInstanceOf(SQLException::class.java)
            .satisfies({ assertThat((it as SQLException).sqlState).isEqualTo("23505") })
            .hasMessageContaining("pk_record_only_transaction_ids")
        assertThat(rows(tx)).isEqualTo(1)
    }

    private fun record(tx: UUID, journal: UUID, pocket: UUID, type: String): Response =
        RestAssured.given().contentType("application/json").body(
            """
            {"transactionId":"$tx","journalId":"$journal","accountId":"$pocket","side":"CREDIT",
             "amount":4.20,"currencyCode":"CZK","type":"$type","description":"posting","producer":"settlement"}
            """.trimIndent(),
        ).post("/api/v1/transactions/record-only")

    private fun stubJournal(
        journal: UUID,
        tx: UUID,
        pocket: UUID,
        syntheticField: String = ",\"synthetic\":false",
        responseJournal: UUID = journal,
    ) {
        LedgerWireMockResource.server.stubFor(
            get(urlEqualTo("/api/v1/journals/$journal")).willReturn(
                okJson(
                    """
                    {"id":"$responseJournal","transactionId":"$tx","status":"POSTED","entryDate":"$ENTRY_DATE",
                     "valueDate":"$ENTRY_DATE","createdAt":"2026-11-30T23:00:00Z"$syntheticField,
                     "lines":[
                      {"id":"${UUID.randomUUID()}","sequence":1,"glAccountId":"${UUID.randomUUID()}","side":"DEBIT",
                       "amount":4.20,"currencyCode":"CZK","baseAmount":4.20,"baseCurrencyCode":"CZK"},
                      {"id":"${UUID.randomUUID()}","sequence":2,"glAccountId":"${UUID.randomUUID()}","side":"CREDIT",
                       "amount":4.20,"currencyCode":"CZK","baseAmount":4.20,"baseCurrencyCode":"CZK",
                       "subAccountId":"$pocket"}]}
                    """.trimIndent(),
                ),
            ),
        )
    }

    private fun postCount() = LedgerWireMockResource.server
        .findAll(postRequestedFor(urlPathMatching("/api/v1/journals.*"))).size

    private fun seedRecordedByInterest(tx: UUID, journal: UUID, pocket: UUID) =
        insertRecorded(tx, journal, pocket, "INTEREST", "transactions", "record-only:interest:$tx")

    private fun insertRecorded(tx: UUID, journal: UUID, pocket: UUID, producer: String, table: String, key: String) {
        dataSource.connection.use { c ->
            c.prepareStatement(
                """
                insert into $table (id, reference_number, type, target_account_id, amount, currency_code,
                  base_amount, base_currency_code, status, value_date, booking_date, idempotency_key,
                  record_only_producer, ledger_journal_id)
                values (?, ?, 'INTEREST', ?, 4.20, 'CZK', 4.20, 'CZK', 'COMPLETED', ?::date, ?::date, ?, ?, ?)
                """.trimIndent(),
            ).use {
                it.setObject(1, tx)
                it.setString(2, "REC-IT-${UUID.randomUUID().toString().take(8)}")
                it.setObject(3, pocket)
                it.setString(4, ENTRY_DATE)
                it.setString(5, ENTRY_DATE)
                it.setString(6, key)
                it.setString(7, producer)
                it.setObject(8, journal)
                it.executeUpdate()
            }
        }
    }

    private fun update(sql: String) = dataSource.connection.use { c ->
        c.createStatement().use { it.executeUpdate(sql) }
    }

    private fun <T> query(sql: String, read: (java.sql.ResultSet) -> T): T =
        dataSource.connection.use { c -> c.createStatement().use { s -> s.executeQuery(sql).use(read) } }

    private fun rows(tx: UUID): Long = query("select count(*) from transactions where id = '$tx'") { r ->
        r.next()
        r.getLong(1)
    }

    private fun column(tx: UUID, name: String): String? =
        query("select $name::text from transactions where id = '$tx'") { r ->
            r.next()
            r.getString(1)
        }

    private fun completedEventTaint(tx: UUID): List<Boolean> = query(
        """
        select synthetic from transaction_outbox
        where aggregate_id = '$tx' and event_type = 'openbank.transactions.transaction.completed'
        """.trimIndent(),
    ) { rows ->
        buildList {
            while (rows.next()) add(rows.getBoolean("synthetic"))
        }
    }

    private fun claimProducer(tx: UUID): String? =
        query("select producer from record_only_transaction_ids where transaction_id = '$tx'") { r ->
            if (r.next()) r.getString(1) else null
        }

    private companion object {
        const val ENTRY_DATE = "2026-11-30"
        const val CONTENDERS = 4
    }
}
