// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.ledger.integration

import com.openbank.libs.testing.containers.PostgresTestResource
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
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

@QuarkusTest
@TestProfile(BillingFeePostingIT.Profile::class)
class BillingFeePostingIT {
    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true

        override fun testResources(): List<QuarkusTestProfile.TestResourceEntry> = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresTestResource::class.java,
                mapOf("db" to "ledger_billing_fee_it"),
            ),
            QuarkusTestProfile.TestResourceEntry(SyntheticTransferEvidenceIT.NoBrokerResource::class.java),
        )

        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.ledger.billing-fee-endpoint.enabled" to "true",
            "openbank.ledger.day-lock.mode" to "enforce",
            "authz.enforce" to "false",
            "quarkus.otel.sdk.disabled" to "true",
        )
    }

    @Inject
    lateinit var db: DataSource

    @Test
    @TestSecurity(user = BILLING, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "billing-posting-test"),
            Claim(key = "azp", value = "openbank-billing"),
            Claim(key = "preferred_username", value = BILLING),
        ],
    )
    fun `posts exactly one charge and reversal across exact and conflicting replays`() {
        val pocket = UUID.randomUUID()
        val key = "fee-it-${UUID.randomUUID()}"
        val charge = charge(key, pocket).then().statusCode(201).extract().jsonPath()
        val journal = charge.getString("id")
        val chargeTxId = UUID.nameUUIDFromBytes(key.toByteArray(Charsets.UTF_8))
        assertThat(charge.getString("transactionId")).isEqualTo(chargeTxId.toString())
        assertThat(charge.getString("origin.kind")).isEqualTo("BILLING_FEE")
        assertThat(charge.getString("origin.submitter")).isEqualTo(BILLING)
        assertThat(charge.getList<String>("lines.side")).containsExactly("DEBIT", "CREDIT")
        assertThat(charge.getString("lines[0].subAccountId")).isEqualTo(pocket.toString())
        assertThat(charge.getString("lines[1].subAccountId")).isNull()
        assertThat(charge(key, pocket, amount = "4.5").then().statusCode(201).extract().path<String>("id"))
            .isEqualTo(journal)
        charge(key, pocket, amount = "4.51").then().statusCode(409)
        charge(key, pocket, accountingClass = "CUSTOMER_DEPOSIT_TERM").then().statusCode(409)
        charge("fee-it-${UUID.randomUUID()}", pocket, accountingClass = "FX_SPOT_POSITION").then().statusCode(422)

        val keys = List(2) { "fee-reversal-it-${UUID.randomUUID()}" }
        val gate = CyclicBarrier(keys.size)
        val workers = Executors.newFixedThreadPool(keys.size)
        val responses = try {
            keys.map { candidate ->
                workers.submit<Response> {
                    gate.await(30, TimeUnit.SECONDS)
                    reverse(candidate, journal)
                }
            }.map { it.get(60, TimeUnit.SECONDS) }
        } finally {
            workers.shutdownNow()
        }
        assertThat(responses.map { it.statusCode }).containsExactlyInAnyOrder(201, 409)
        val winner = responses.indexOfFirst { it.statusCode == 201 }
        val reverseKey = keys[winner]
        val reversal = responses[winner].jsonPath()
        val reversalTxId = UUID.nameUUIDFromBytes(reverseKey.toByteArray(Charsets.UTF_8))
        assertThat(reversal.getString("transactionId")).isEqualTo(reversalTxId.toString())
        assertThat(reversal.getList<String>("lines.side")).containsExactly("CREDIT", "DEBIT")
        assertThat(reversal.getString("lines[0].subAccountId")).isEqualTo(pocket.toString())
        assertThat(reverse(reverseKey, journal).then().statusCode(201).extract().path<String>("id"))
            .isEqualTo(reversal.getString("id"))
        reverse("fee-reversal-it-${UUID.randomUUID()}", journal).then().statusCode(409)
        reverse("fee-reversal-it-${UUID.randomUUID()}", reversal.getString("id")).then().statusCode(409)

        assertThat(journalCount(chargeTxId)).isEqualTo(1)
        assertThat(journalCount(reversalTxId)).isEqualTo(1)
        val reversalOf = db.connection.use { connection ->
            connection.prepareStatement("SELECT origin_reversal_of_transaction_id FROM journal_entries WHERE id = ?")
                .use { query ->
                    query.setObject(1, UUID.fromString(reversal.getString("id")))
                    query.executeQuery().use { rows ->
                        check(rows.next())
                        rows.getObject(1, UUID::class.java)
                    }
                }
        }
        assertThat(reversalOf).isEqualTo(chargeTxId)
    }

    @Test
    @TestSecurity(user = BILLING, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "billing-posting-test"),
            Claim(key = "azp", value = "openbank-billing"),
            Claim(key = "preferred_username", value = BILLING),
        ],
    )
    fun `verified billing cannot call the generic journal post even in advisory mode`() {
        val transactionId = UUID.randomUUID()
        val body = """
            {
              "idempotencyKey":"generic-it-$transactionId",
              "transactionId":"$transactionId",
              "entryDate":"2026-01-20",
              "valueDate":"2026-01-20",
              "createdBy":"$transactionId",
              "lines":[]
            }
        """.trimIndent()
        given().contentType("application/json").body(body)
            .post("/api/v1/journals").then().statusCode(403)
        assertThat(journalCount(transactionId)).isZero()
    }

    @Test
    @TestSecurity(user = BILLING, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "foreign-client-test"),
            Claim(key = "azp", value = "openbank-other"),
            Claim(key = "preferred_username", value = BILLING),
        ],
    )
    fun `matching username from another client cannot post a billing fee`() {
        charge("fee-it-${UUID.randomUUID()}", UUID.randomUUID()).then().statusCode(403)
    }

    @Test
    @TestSecurity(user = BILLING, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "billing-posting-test"),
            Claim(key = "azp", value = "openbank-billing"),
            Claim(key = "preferred_username", value = BILLING),
        ],
    )
    fun `reversal left without a journal posts once on the open day after its reserved day closes`() {
        val journal = charge("fee-it-${UUID.randomUUID()}", UUID.randomUUID())
            .then().statusCode(201).extract().path<String>("id")
        val otherJournal = charge("fee-it-${UUID.randomUUID()}", UUID.randomUUID())
            .then().statusCode(201).extract().path<String>("id")
        val key = "fee-reversal-it-${UUID.randomUUID()}"
        failInsert(key) { reverse(key, journal).then().statusCode(500) }
        assertThat(journalCount(txId(key))).isZero()
        val reserved = intentDate(key)

        withDayClosed(reserved) { openDay ->
            val reversal = reverse(key, journal).then().statusCode(201).extract().jsonPath()
            assertThat(reversal.getString("entryDate")).isEqualTo(openDay.toString())
            assertThat(reversal.getString("valueDate")).isEqualTo(openDay.toString())
            assertThat(intentDate(key)).isEqualTo(openDay)
            assertThat(reverse(key, journal).then().statusCode(201).extract().path<String>("id"))
                .isEqualTo(reversal.getString("id"))
            // The moved intent stays bound to its original journal and keeps the single reversal slot.
            reverse(key, otherJournal).then().statusCode(409)
            reverse("fee-reversal-it-${UUID.randomUUID()}", journal).then().statusCode(409)
        }
        assertThat(journalCount(txId(key))).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = BILLING, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "billing-posting-test"),
            Claim(key = "azp", value = "openbank-billing"),
            Claim(key = "preferred_username", value = BILLING),
        ],
    )
    fun `concurrent replays of a stranded reversal create one journal on the open day`() {
        val journal = charge("fee-it-${UUID.randomUUID()}", UUID.randomUUID())
            .then().statusCode(201).extract().path<String>("id")
        val key = "fee-reversal-it-${UUID.randomUUID()}"
        failInsert(key) { reverse(key, journal).then().statusCode(500) }

        withDayClosed(intentDate(key)) { openDay ->
            val gate = CyclicBarrier(REPLAYS)
            val responses = onWorkers(REPLAYS) { workers ->
                List(REPLAYS) {
                    workers.submit<Response> {
                        gate.await(30, TimeUnit.SECONDS)
                        reverse(key, journal)
                    }
                }.map { it.get(60, TimeUnit.SECONDS) }
            }
            assertThat(responses.map { it.statusCode }).containsOnly(201)
            assertThat(responses.map { it.path<String>("id") }.toSet()).hasSize(1)
            assertThat(responses.map { it.path<String>("entryDate") }).containsOnly(openDay.toString())
            assertThat(intentDate(key)).isEqualTo(openDay)
        }
        assertThat(journalCount(txId(key))).isEqualTo(1)
    }

    /**
     * The dangerous interleaving: one attempt passed the day lock and is inserting its journal when the
     * day closes and a replay wants to move the date. The replay must wait for that insert, then return
     * its journal without moving the intent.
     */
    @Test
    @TestSecurity(user = BILLING, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "billing-posting-test"),
            Claim(key = "azp", value = "openbank-billing"),
            Claim(key = "preferred_username", value = BILLING),
        ],
    )
    fun `replay never moves the date past a journal that is still being inserted`() {
        val journal = charge("fee-it-${UUID.randomUUID()}", UUID.randomUUID())
            .then().statusCode(201).extract().path<String>("id")
        val key = "fee-reversal-it-${UUID.randomUUID()}"
        onWorkers(2) { workers ->
            withInsertTrigger(key, "PERFORM pg_advisory_xact_lock($INSERT_GATE);") {
                db.connection.use { gate ->
                    gate.createStatement().use { it.execute("SELECT pg_advisory_lock($INSERT_GATE)") }
                    var held = true
                    try {
                        val inserting = workers.submit<Response> { reverse(key, journal) }
                        assertThat(await { blocked("advisory") }).describedAs("first attempt reached insert").isTrue()
                        val reserved = intentDate(key)
                        withDayClosed(reserved) {
                            val replay = workers.submit<Response> { reverse(key, journal) }
                            assertThat(await { blocked("transactionid") || replay.isDone })
                                .describedAs("replay reached the intent").isTrue()
                            gate.createStatement().use { it.execute("SELECT pg_advisory_unlock($INSERT_GATE)") }
                            held = false
                            val responses = listOf(inserting, replay).map { it.get(60, TimeUnit.SECONDS) }
                            assertThat(responses.map { it.statusCode }).containsOnly(201)
                            assertThat(responses.map { it.path<String>("id") }.toSet()).hasSize(1)
                            assertThat(responses.map { it.path<String>("entryDate") })
                                .containsOnly(reserved.toString())
                            assertThat(intentDate(key)).isEqualTo(reserved)
                            reverse(key, journal).then().statusCode(201)
                        }
                    } finally {
                        if (held) {
                            gate.createStatement().use { it.execute("SELECT pg_advisory_unlock($INSERT_GATE)") }
                        }
                    }
                }
            }
        }
        assertThat(journalCount(txId(key))).isEqualTo(1)
    }

    /**
     * Charges keep the refusal on purpose: billing marks the fee FAILED on this code and re-bills it
     * under a new approved key, so a late delivery of the old key must never post a second charge.
     */
    @Test
    @TestSecurity(user = BILLING, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "billing-posting-test"),
            Claim(key = "azp", value = "openbank-billing"),
            Claim(key = "preferred_username", value = BILLING),
        ],
    )
    fun `charge left without a journal stays refused after its reserved day closes`() {
        val key = "fee-it-${UUID.randomUUID()}"
        val pocket = UUID.randomUUID()
        failInsert(key) { charge(key, pocket).then().statusCode(500) }
        val reserved = intentDate(key)
        withDayClosed(reserved) {
            val refused = charge(key, pocket).then().statusCode(409).extract()
            assertThat(refused.path<String>("code")).isEqualTo("ACCOUNTING_DAY_CLOSED")
            assertThat(intentDate(key)).isEqualTo(reserved)
        }
        assertThat(journalCount(txId(key))).isZero()
    }

    @Test
    @TestSecurity(user = BILLING, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "billing-posting-test"),
            Claim(key = "azp", value = "openbank-billing"),
            Claim(key = "preferred_username", value = BILLING),
        ],
    )
    fun `accepts keys of every printable cycle and refuses one altered by header encoding`() {
        val suffix = "${UUID.randomUUID()}-f1-CZK"
        val journal = charge("fee-2026/07 (late)-$suffix", UUID.randomUUID())
            .then().statusCode(201).extract().path<String>("id")
        reverse("fee-reversal-2026/07 (late)-$suffix", journal).then().statusCode(201)
        // HTTP clients replace characters a header cannot carry with '?', which would merge two cycles.
        charge("fee-2026?07-$suffix", UUID.randomUUID()).then().statusCode(422)
    }

    private fun <T> onWorkers(count: Int, block: (ExecutorService) -> T): T {
        val workers = Executors.newFixedThreadPool(count)
        return try {
            block(workers)
        } finally {
            workers.shutdownNow()
        }
    }

    private fun txId(key: String): UUID = UUID.nameUUIDFromBytes(key.toByteArray(Charsets.UTF_8))

    private fun execute(sql: String) = db.connection.use { connection ->
        connection.createStatement().use { it.execute(sql) }
    }

    private fun failInsert(key: String, block: () -> Unit) =
        withInsertTrigger(key, "RAISE EXCEPTION 'forced journal insert failure';", block)

    /** Runs [action] inside the database whenever the journal of [key] is inserted. */
    private fun withInsertTrigger(key: String, action: String, block: () -> Unit) {
        execute(
            "CREATE FUNCTION billing_fee_it_insert() RETURNS trigger LANGUAGE plpgsql AS " +
                "\$\$ BEGIN $action RETURN NEW; END \$\$",
        )
        execute(
            "CREATE TRIGGER billing_fee_it_insert BEFORE INSERT ON journal_entries FOR EACH ROW " +
                "WHEN (NEW.transaction_id = '${txId(key)}') EXECUTE FUNCTION billing_fee_it_insert()",
        )
        try {
            block()
        } finally {
            execute("DROP TRIGGER billing_fee_it_insert ON journal_entries")
            execute("DROP FUNCTION billing_fee_it_insert()")
        }
    }

    /** Closes [day] and opens the next one, then restores the calendar for the other tests. */
    private fun withDayClosed(day: LocalDate, block: (LocalDate) -> Unit) {
        val next = day.plusDays(1)
        execute(
            "INSERT INTO ledger_accounting_day (id, business_date, status, opened_at, opened_by) VALUES " +
                "(gen_random_uuid(), '$day', 'CUTOFF', now(), 'it'), " +
                "(gen_random_uuid(), '$next', 'OPEN', now(), 'it')",
        )
        try {
            block(next)
        } finally {
            execute("DELETE FROM ledger_accounting_day WHERE business_date IN ('$day', '$next')")
        }
    }

    private fun intentDate(key: String): LocalDate = db.connection.use { connection ->
        connection.prepareStatement("SELECT posting_date FROM ledger_billing_fee_intents WHERE idempotency_key = ?")
            .use { query ->
                query.setString(1, key)
                query.executeQuery().use { rows ->
                    check(rows.next())
                    rows.getObject(1, LocalDate::class.java)
                }
            }
    }

    private fun blocked(lockType: String): Boolean = db.connection.use { connection ->
        connection.prepareStatement("SELECT EXISTS (SELECT 1 FROM pg_locks WHERE NOT granted AND locktype = ?)")
            .use { query ->
                query.setString(1, lockType)
                query.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
            }
    }

    private fun await(ready: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (System.nanoTime() < deadline) {
            if (ready()) return true
            Thread.sleep(50)
        }
        return ready()
    }

    private fun charge(
        key: String,
        pocket: UUID,
        amount: String = "4.50",
        accountingClass: String = "CUSTOMER_DEPOSIT_DEMAND",
    ) = given().contentType("application/json").header("Idempotency-Key", key)
        .body(
            """{"pocketId":"$pocket","amount":$amount,"currency":"CZK","accountingClass":"$accountingClass"}""",
        ).post(PATH)

    private fun reverse(key: String, journal: String) = given().header("Idempotency-Key", key)
        .post("$PATH/$journal/reversal")

    private fun journalCount(txId: UUID): Int = db.connection.use { connection ->
        connection.prepareStatement("SELECT count(*) FROM journal_entries WHERE transaction_id = ?").use { query ->
            query.setObject(1, txId)
            query.executeQuery().use { rows ->
                check(rows.next())
                rows.getInt(1)
            }
        }
    }

    companion object {
        const val BILLING = "service-account-openbank-billing"
        private const val PATH = "/api/v1/journals/billing-fees"
        private const val REPLAYS = 6
        private const val INSERT_GATE = 1_905_500L
    }
}
