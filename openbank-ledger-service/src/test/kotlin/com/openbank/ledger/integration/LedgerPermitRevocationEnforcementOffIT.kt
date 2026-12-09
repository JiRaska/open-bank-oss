// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@TestSecurity(user = "service-account-openbank-balance-it", roles = ["ROLE_API"])
class LedgerPermitRevocationEnforcementOffIT {
    private val pocket = UUID.randomUUID()
    private val shop = UUID.randomUUID()

    /**
     * With legal enforcement OFF (the default) the fence consumes no permit, so a booked debit's
     * permit still reads unconsumed. Revocation must answer from the journal, or Balance would
     * release (and re-count) a debit that already left the account.
     */
    @Test
    fun `with enforcement off a booked debit reads BOOKED, never revocable`() {
        enroll()
        val revision = given().get("/api/v1/ledger/restrictions/accounts/$pocket").then().statusCode(200)
            .extract().jsonPath().getLong("revision")
        val booked = posting("100.00", shop)
        permit(booked, "100.00", revision).statusCode(200)
        postJournal(booked).statusCode(201)
        expire(booked)
        assertThat(revoke(booked)).isEqualTo("BOOKED")
        val unused = posting("50.00", shop)
        permit(unused, "50.00", revision).statusCode(200)
        expire(unused)
        assertThat(revoke(unused)).isEqualTo("REVOKED")
        // Flag-independent: the released transaction can never book afterwards.
        postJournal(unused).statusCode(409)
        // An unrelated transaction still books freely with enforcement off.
        postJournal(posting("1.00", shop)).statusCode(201)
    }

    @Test
    fun `a release on a never-enrolled account binds - the same transaction can never book afterwards`() {
        // No enroll(): the fence has no restriction state for this account at all.
        val released = posting("25.00", shop)
        assertThat(revoke(released)).isEqualTo("NONE")
        postJournal(released).statusCode(409)
        assertThat(revoke(released)).isEqualTo("NONE")
        // The account stays unrestricted for everything else.
        postJournal(posting("25.00", shop)).statusCode(201)
        explainTombstoneLookup()
    }

    @Test
    fun `a revocation waits for a real in-flight posting and then answers BOOKED`() {
        val booked = posting("5.00", shop)
        withBarrier("pause_v55_in_flight_posting", "journal_entries", POSTING_BARRIER_LOCK) { barrier ->
            val pool = Executors.newFixedThreadPool(2)
            try {
                val postingResult = pool.submit<Int> { postJournal(booked).extract().statusCode() }
                val postingPid = awaitBlockedBy(backendPid(barrier))
                val revocation = pool.submit<String> { revoke(booked) }
                awaitBlockedBy(postingPid)

                barrier.commit()
                assertThat(postingResult.get(30, TimeUnit.SECONDS)).isEqualTo(201)
                assertThat(revocation.get(30, TimeUnit.SECONDS)).isEqualTo("BOOKED")
            } finally {
                barrier.rollback()
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun `a committed revocation release refuses the waiting real posting`() {
        val released = posting("5.00", shop)
        withBarrier("pause_v55_in_flight_release", "ledger_restriction_revocation", RELEASE_BARRIER_LOCK) { barrier ->
            val pool = Executors.newFixedThreadPool(2)
            try {
                val revocation = pool.submit<String> { revoke(released) }
                val revocationPid = awaitBlockedBy(backendPid(barrier))
                val postingResult = pool.submit<Int> { postJournal(released).extract().statusCode() }
                awaitBlockedBy(revocationPid)

                barrier.commit()
                assertThat(revocation.get(30, TimeUnit.SECONDS)).isEqualTo("NONE")
                assertThat(postingResult.get(30, TimeUnit.SECONDS)).isEqualTo(409)
            } finally {
                barrier.rollback()
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun `a permit issuance already waiting on a committed release cannot recreate authority`() {
        enroll()
        val revision = given().get("/api/v1/ledger/restrictions/accounts/$pocket").then().statusCode(200)
            .extract().jsonPath().getLong("revision")
        val released = posting("5.00", shop)
        withBarrier("pause_v55_issuance_release", "ledger_restriction_revocation", ISSUANCE_BARRIER_LOCK) { barrier ->
            val pool = Executors.newFixedThreadPool(2)
            try {
                val revocation = pool.submit<String> { revoke(released) }
                val revocationPid = awaitBlockedBy(backendPid(barrier))
                val issuance = pool.submit<Int> { permit(released, "5.00", revision).extract().statusCode() }
                awaitBlockedBy(revocationPid)

                barrier.commit()
                assertThat(revocation.get(30, TimeUnit.SECONDS)).isEqualTo("NONE")
                assertThat(issuance.get(30, TimeUnit.SECONDS)).isEqualTo(409)
            } finally {
                barrier.rollback()
                pool.shutdownNow()
            }
        }
        assertThat(revoke(released)).isEqualTo("NONE")
        postJournal(released).statusCode(409)
    }

    @Test
    fun `V55 NONE and REVOKED tombstones stay safe with enforcement off and exempt reversals`() {
        val none = posting("5.00", shop)
        assertThat(revoke(none)).isEqualTo("NONE")
        postJournal(none).statusCode(409)

        enroll()
        val revision = given().get("/api/v1/ledger/restrictions/accounts/$pocket").then().statusCode(200)
            .extract().jsonPath().getLong("revision")
        val revoked = posting("5.00", shop)
        permit(revoked, "5.00", revision).statusCode(200)
        expire(revoked)
        assertThat(revoke(revoked)).isEqualTo("REVOKED")
        postJournal(revoked).statusCode(409)

        listOf("NONE", "REVOKED").forEach { outcome ->
            val original = posting("5.00", shop)
            val journal = postJournal(original).statusCode(201).extract().jsonPath().getString("id")
            sql(
                "INSERT INTO ledger_restriction_revocation (account_id, currency, transaction_id, outcome) " +
                    "VALUES ('$shop', 'CZK', '${original["transactionId"]}', '$outcome')",
            )
            given().contentType(ContentType.JSON)
                .body(mapOf("reason" to "V55 rollback compatibility", "reversedBy" to UUID.randomUUID()))
                .post("/api/v1/journals/$journal/reverse").then().statusCode(200)
        }
    }

    private fun withBarrier(name: String, table: String, lock: Long, block: (Connection) -> Unit) {
        sql(
            "CREATE FUNCTION $name() RETURNS trigger LANGUAGE plpgsql AS \$\$ " +
                "BEGIN PERFORM pg_advisory_xact_lock($lock); RETURN NEW; END; \$\$",
            "CREATE TRIGGER $name BEFORE INSERT ON $table FOR EACH ROW EXECUTE FUNCTION $name()",
        )
        try {
            connection().use { barrier ->
                barrier.autoCommit = false
                lockBarrier(barrier, lock)
                block(barrier)
            }
        } finally {
            sql("DROP TRIGGER IF EXISTS $name ON $table", "DROP FUNCTION IF EXISTS $name()")
        }
    }

    private fun lockBarrier(barrier: Connection, lock: Long) {
        barrier.createStatement().use { it.execute("SELECT pg_advisory_xact_lock($lock)") }
    }

    private fun awaitBlockedBy(blocker: Int): Int = connection().use { observer ->
        observer.prepareStatement(
            "SELECT pid FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)) ORDER BY pid LIMIT 1",
        ).use { statement ->
            statement.setInt(1, blocker)
            awaitBlockedPid(statement, blocker)
        }
    }

    private fun awaitBlockedPid(statement: PreparedStatement, blocker: Int): Int {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val blocked = findBlockedBy(statement)
            if (blocked != null) return blocked
            Thread.sleep(20)
        }
        throw AssertionError("No PostgreSQL backend blocked by $blocker")
    }

    private fun findBlockedBy(statement: PreparedStatement): Int? = statement.executeQuery().use { rows ->
        if (rows.next()) rows.getInt(1) else null
    }

    private fun backendPid(db: Connection): Int = db.createStatement().use { statement ->
        statement.executeQuery("SELECT pg_backend_pid()").use {
            check(it.next())
            it.getInt(1)
        }
    }

    private fun connection() = ConfigProvider.getConfig().let { config ->
        DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        )
    }

    private fun explainTombstoneLookup() {
        val config = ConfigProvider.getConfig()
        DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use { db ->
            db.prepareStatement(
                "EXPLAIN SELECT count(*) FROM ledger_restriction_revocation " +
                    "WHERE account_id = ? AND currency = 'CZK' AND transaction_id = ?",
            ).use { sql ->
                sql.setObject(1, pocket)
                sql.setObject(2, UUID.randomUUID())
                val plan = sql.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
                assertThat(plan.joinToString("\n")).containsIgnoringCase("Index")
            }
        }
    }

    @Test
    fun `a booked debit whose line currency differs from its base currency still reads BOOKED`() {
        enroll()
        val revision = given().get("/api/v1/ledger/restrictions/accounts/$pocket").then().statusCode(200)
            .extract().jsonPath().getLong("revision")
        val fx = posting("100.00", shop).let { p ->
            @Suppress("UNCHECKED_CAST")
            val lines = (p["lines"] as List<Map<String, Any?>>).map {
                it + mapOf("amount" to "4.00", "currencyCode" to "EUR", "fxRate" to "25")
            }
            p + ("lines" to lines)
        }
        permit(fx, "100.00", revision).statusCode(200)
        postJournal(fx).statusCode(201)
        expire(fx)
        assertThat(revoke(fx)).isEqualTo("BOOKED")
    }

    private fun enroll() {
        given().contentType(ContentType.JSON).body(
            mapOf(
                "schemaVersion" to 1,
                "revision" to 1,
                "source" to "LEGAL",
                "scope" to mapOf("type" to "POCKET", "id" to pocket, "currency" to "CZK"),
                "legalKind" to "ENFORCEMENT",
                "disposition" to "HOLD",
                "amount" to mapOf("type" to "LIMITED", "value" to "10000.00", "currency" to "CZK"),
                "tippingOff" to "NONE",
                "contentSha256" to "a".repeat(64),
            ),
        ).put("/api/v1/ledger/restrictions/${UUID.randomUUID()}").then().statusCode(200)
    }

    private fun posting(amount: String, to: UUID): Map<String, Any?> {
        val tx = UUID.randomUUID()
        val today = LocalDate.now().toString()
        fun leg(side: String, sub: UUID) = mapOf(
            "glAccountId" to GL,
            "side" to side,
            "amount" to amount,
            "currencyCode" to "CZK",
            "baseAmount" to amount,
            "baseCurrencyCode" to "CZK",
            "subAccountId" to sub.toString(),
        )
        return mapOf(
            "idempotencyKey" to tx.toString(),
            "transactionId" to tx.toString(),
            "entryDate" to today,
            "valueDate" to today,
            "description" to "protected amount acceptance",
            "createdBy" to UUID.randomUUID().toString(),
            "lines" to listOf(leg("DEBIT", pocket), leg("CREDIT", to)),
        )
    }

    private fun permit(posting: Map<String, Any?>, amount: String, revision: Long) =
        given().contentType(ContentType.JSON).header("Idempotency-Key", posting["idempotencyKey"].toString()).body(
            mapOf(
                "accountId" to pocket,
                "currency" to "CZK",
                "amount" to amount,
                "transactionId" to posting["transactionId"],
                "accountRevision" to revision,
                "verificationRef" to UUID.randomUUID(),
                "actorPartyId" to UUID.randomUUID(),
                "reservationRef" to UUID.randomUUID(),
                "expiresAt" to Instant.now().plusSeconds(300).toString(),
                "posting" to posting,
            ),
        ).post("/api/v1/ledger/restrictions/permits").then()

    private fun sql(vararg statements: String) {
        val config = ConfigProvider.getConfig()
        DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use { db -> statements.forEach { stmt -> db.createStatement().use { it.execute(stmt) } } }
    }

    private fun revoke(posting: Map<String, Any?>): String = given().contentType(ContentType.JSON)
        .header("Idempotency-Key", posting["transactionId"].toString())
        .post(
            "/api/v1/ledger/restrictions/permits/${posting["transactionId"]}/revocation?accountId=$pocket&currency=CZK",
        )
        .then().statusCode(200).extract().jsonPath().getString("outcome")

    private fun expire(posting: Map<String, Any?>) = sql(
        "ALTER TABLE ledger_restriction_permit DISABLE TRIGGER ledger_restriction_permit_guard",
        "UPDATE ledger_restriction_permit SET valid_until = now() - interval '1 day' " +
            "WHERE transaction_id = '${posting["transactionId"]}'",
        "ALTER TABLE ledger_restriction_permit ENABLE TRIGGER ledger_restriction_permit_guard",
    )

    private fun postJournal(posting: Map<String, Any?>) =
        given().contentType(ContentType.JSON).body(posting).post("/api/v1/journals").then()

    private companion object {
        const val GL = "a0000000-0000-0000-0000-000000000002"
        const val POSTING_BARRIER_LOCK = 837162837162837161L
        const val RELEASE_BARRIER_LOCK = 837162837162837162L
        const val ISSUANCE_BARRIER_LOCK = 837162837162837163L
    }
}
