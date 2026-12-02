// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.integration

import com.openbank.ledger.application.port.`in`.GetJournalQuery
import com.openbank.ledger.application.port.`in`.JournalLineRequest
import com.openbank.ledger.application.port.`in`.LedgerUseCase
import com.openbank.ledger.application.port.`in`.PostJournalCommand
import com.openbank.ledger.application.port.`in`.ReverseJournalCommand
import com.openbank.ledger.domain.model.JournalSide
import com.openbank.ledger.domain.model.LedgerConflictException
import com.openbank.ledger.infrastructure.persistence.repository.RestrictionPermitIssuer
import com.openbank.ledger.infrastructure.persistence.repository.VerifiedDebitReservation
import com.openbank.libs.domain.money.Money
import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.vertx.VertxContextSupport
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.smallrye.mutiny.coroutines.asUni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.config.ConfigProvider
import org.jboss.logging.Logger
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Drives the restriction fence through its production enrolment path (PUT
 * /api/v1/ledger/restrictions/{id}) and the real journal write path on PostgreSQL. No test writes
 * the restriction tables directly except to simulate a concurrent revocation holding the lock.
 */
@QuarkusTest
@TestProfile(LedgerRestrictionFenceIT.LegalEnforcementOn::class)
@QuarkusTestResource(PostgresTestResource::class)
@TestSecurity(user = "service-account-openbank-legal-process", roles = ["ROLE_API"])
class LedgerRestrictionFenceIT {
    @Inject
    lateinit var ledger: LedgerUseCase

    @Inject
    lateinit var issuer: RestrictionPermitIssuer

    private val pocket = UUID.randomUUID()
    private val settlement = UUID.randomUUID()

    // --- enrolment ------------------------------------------------------------------------------

    @Test
    fun `unenrolled account debits freely and takes no restriction lock`() {
        connection().use { holder ->
            holder.autoCommit = false
            holder.prepareStatement("SELECT pg_advisory_xact_lock(ledger_restriction_lock_key(?))").use {
                it.setObject(1, pocket)
                it.execute()
            }
            // Would block for the 10 s timeout if the fence took the lock on an unenrolled account.
            Executors.newSingleThreadExecutor().use { ex ->
                assertThat(ex.submit<UUID> { post(debit()) }.get(10, TimeUnit.SECONDS)).isNotNull()
            }
            holder.rollback()
        }
        explainExistenceCheck()
    }

    @Test
    fun `legal restriction makes every debit need a current permit, exactly once`() {
        val revision = put(legalHold(UUID.randomUUID(), 1)).accountRevision
        val command = debit()
        assertDenied(command)
        val reservation = reservation(command, revision)
        assertThat(issue(command, reservation)).isTrue()
        assertThat(issue(command, reservation)).isTrue() // idempotent replay
        assertThat(issue(command, reservation.copy(actorPartyId = UUID.randomUUID()))).isFalse()
        val redirected = command.copy(
            lines = listOf(command.lines.first(), command.lines.last().copy(subAccountId = UUID.randomUUID())),
        )
        assertDenied(redirected)
        val posted = post(command)
        assertThat(post(command)).isEqualTo(posted) // idempotency key replay, no second debit
        assertThat(count("journal_entries WHERE transaction_id = ?", command.transactionId)).isEqualTo(1)
        // A second debit of the same transaction cannot reuse the consumed permit.
        assertDenied(command.copy(idempotencyKey = UUID.randomUUID().toString()))
        assertThat(
            count(
                "ledger_outbox WHERE event_type = 'RestrictionProjected' AND aggregate_id IN " +
                    "(SELECT restriction_id FROM ledger_restriction WHERE account_id = ?)",
                pocket,
            ),
        ).isEqualTo(1)
    }

    @Test
    fun `a new restriction revision invalidates an unconsumed permit`() {
        val id = UUID.randomUUID()
        val r1 = put(legalHold(id, 1)).accountRevision
        val command = debit()
        assertThat(issue(command, reservation(command, r1))).isTrue()
        val r2 = put(legalHold(id, 2, sha = "b")).accountRevision
        assertThat(r2).isGreaterThan(r1)
        assertDenied(command)
        assertThat(issue(command, reservation(command, r1))).isFalse()
        assertThat(issue(command, reservation(command, r2))).isTrue()
        post(command)
    }

    @Test
    fun `reversal of a credit to a legally restricted pocket needs and accepts a reversal permit`() {
        val credit = debit().let { c ->
            c.copy(
                lines = c.lines.map {
                    it.copy(
                        side = if (it.side ==
                            JournalSide.DEBIT
                        ) {
                            JournalSide.CREDIT
                        } else {
                            JournalSide.DEBIT
                        },
                    )
                },
            )
        }
        val original = post(credit)
        val revision = put(legalHold(UUID.randomUUID(), 1)).accountRevision
        assertThatThrownBy { reverse(original) }.isInstanceOf(LedgerConflictException::class.java)
        val entry = journal(original)
        val reservation = reservation(credit, revision)
        assertThat(issueReversal(entry, reservation)).isTrue()
        // reverseJournal answers the ORIGINAL (now REVERSED); assert the compensating entry by row.
        assertThat(reverse(original)).isEqualTo(original)
        assertThat(journal(original).status.name).isEqualTo("REVERSED")
        assertThat(count("journal_entries WHERE reversal_of = ?", original)).isEqualTo(1)
    }

    @Test
    fun `two concurrent debits racing for one permit - exactly one posts`() {
        val revision = put(legalHold(UUID.randomUUID(), 1)).accountRevision
        val command = debit()
        assertThat(issue(command, reservation(command, revision))).isTrue()
        // Same posting (same transaction and intent), different idempotency keys: two separate
        // journal transactions, released together, both eligible for the same unconsumed permit.
        val contenders = listOf(command, command.copy(idempotencyKey = UUID.randomUUID().toString()))
        val start = java.util.concurrent.CountDownLatch(1)
        val results = Executors.newFixedThreadPool(contenders.size).use { pool ->
            contenders.map { c ->
                pool.submit<Result<UUID>> {
                    start.await()
                    runCatching { post(c) }
                }
            }.also { start.countDown() }.map { it.get(30, TimeUnit.SECONDS) }
        }
        assertThat(results.count { it.isSuccess }).isEqualTo(1)
        assertThat(results.single { it.isFailure }.exceptionOrNull())
            .isInstanceOf(LedgerConflictException::class.java)
        assertThat(count("journal_entries WHERE transaction_id = ?", command.transactionId)).isEqualTo(1)
        val consumed = "ledger_restriction_permit WHERE transaction_id = ? AND consumed_by IS NOT NULL"
        assertThat(count(consumed, command.transactionId)).isEqualTo(1)
    }

    @Test
    fun `revocation holding the lock first wins against a permitted debit`() {
        val revision = put(legalHold(UUID.randomUUID(), 1)).accountRevision
        val command = debit()
        assertThat(issue(command, reservation(command, revision))).isTrue()
        connection().use { revocation ->
            revocation.autoCommit = false
            val blocker = backendPid(revocation)
            revocation.prepareStatement("SELECT pg_advisory_xact_lock(ledger_restriction_lock_key(?))").use {
                it.setObject(1, pocket)
                it.execute()
            }
            revocation.prepareStatement(
                "UPDATE ledger_restriction_account SET revision = revision + 1 WHERE account_id = ?",
            ).use {
                it.setObject(1, pocket)
                check(it.executeUpdate() == 1)
            }
            Executors.newSingleThreadExecutor().use { ex ->
                val result = ex.submit<Result<UUID>> { runCatching { post(command) } }
                awaitAdvisoryWait(blocker)
                revocation.commit()
                assertThat(result.get(10, TimeUnit.SECONDS).exceptionOrNull())
                    .isInstanceOf(LedgerConflictException::class.java)
            }
        }
        assertThat(count("journal_entries WHERE transaction_id = ?", command.transactionId)).isZero()
    }

    @Test
    fun `non-legal pending restriction fails closed on its own scope only`() {
        val id = UUID.randomUUID()
        put(snapshot(id, 1, source = "AML", tipping = "RESTRICTED", disposition = "PENDING", scope = accountScope()))
        assertThatThrownBy { post(debit()) }.isInstanceOf(LedgerConflictException::class.java)
            .hasMessageContaining("blocked for debits")
        // Another, unrestricted account is untouched by this scope.
        val other = LedgerRestrictionFenceIT()
        assertThat(post(other.debitFor(UUID.randomUUID(), settlement))).isNotNull()
        put(snapshot(id, 2, source = "AML", tipping = "RESTRICTED", disposition = "RELEASE", scope = accountScope()))
        assertThat(post(debit())).isNotNull()
    }

    @Test
    fun `non-legal full block beats a legal permit`() {
        val revision1 = put(legalHold(UUID.randomUUID(), 1)).accountRevision
        val revision2 = put(
            snapshot(
                UUID.randomUUID(),
                1,
                source = "OPERATOR",
                amount = mapOf("type" to "FULL"),
                scope = accountScope(),
            ),
        ).accountRevision
        assertThat(revision2).isGreaterThan(revision1)
        val command = debit()
        assertThat(issue(command, reservation(command, revision2))).isTrue()
        assertThatThrownBy { post(command) }.isInstanceOf(LedgerConflictException::class.java)
            .hasMessageContaining("blocked for debits")
    }

    @Test
    fun `a limited hold redelivered unchanged is a duplicate, and an over-precise amount is refused`() {
        val id = UUID.randomUUID()
        assertThat(put(legalHold(id, 1)).outcome).isEqualTo("APPLY")
        // Stored as NUMERIC(19,4) and read back as 1000.0000: must still compare equal.
        assertThat(put(legalHold(id, 1)).outcome).isEqualTo("DUPLICATE")
        val tooFine = snapshot(
            UUID.randomUUID(),
            1,
            amount = mapOf(
                "type" to "LIMITED",
                "value" to "1.00001",
                "currency" to "CZK",
            ),
        )
        given().contentType(ContentType.JSON).body(tooFine - "_id")
            .put("/api/v1/ledger/restrictions/${UUID.randomUUID()}").then().statusCode(400)
    }

    @Test
    fun `a consumed permit cannot be unclaimed or deleted`() {
        val revision = put(legalHold(UUID.randomUUID(), 1)).accountRevision
        val command = debit()
        assertThat(issue(command, reservation(command, revision))).isTrue()
        post(command)
        connection().use { db ->
            listOf(
                "UPDATE ledger_restriction_permit SET consumed_by = NULL WHERE transaction_id = ?",
                "DELETE FROM ledger_restriction_permit WHERE transaction_id = ?",
            ).forEach { sql ->
                assertThatThrownBy {
                    db.prepareStatement(sql).use {
                        it.setObject(1, command.transactionId)
                        it.executeUpdate()
                    }
                }.hasMessageContaining("permit")
            }
        }
    }

    @Test
    fun `stale, duplicate, conflicting and unsupported deliveries`() {
        val id = UUID.randomUUID()
        assertThat(put(snapshot(id, 2, disposition = "RELEASE", sha = "c")).outcome).isEqualTo("APPLY")
        assertThat(put(snapshot(id, 1)).outcome).isEqualTo("STALE") // old hold cannot resurrect
        assertThat(put(snapshot(id, 2, disposition = "RELEASE", sha = "c")).outcome).isEqualTo("DUPLICATE")
        assertThat(post(debit())).isNotNull()
        given().contentType(ContentType.JSON).body(snapshot(id, 2, disposition = "RELEASE", sha = "d") - "_id")
            .put("/api/v1/ledger/restrictions/$id").then().statusCode(409)
        val party = snapshot(
            UUID.randomUUID(),
            1,
            amount = mapOf("type" to "FULL"),
            scope = mapOf(
                "type" to "PARTY",
                "id" to UUID.randomUUID(),
            ),
        )
        given().contentType(ContentType.JSON).body(party - "_id")
            .put("/api/v1/ledger/restrictions/${UUID.randomUUID()}").then().statusCode(400)
        // Need-to-know: the reason stays with the owner; the ledger refuses to receive it.
        given().contentType(ContentType.JSON).body(
            snapshot(UUID.randomUUID(), 1) - "_id" + ("reasonCode" to "GARNISHMENT"),
        )
            .put("/api/v1/ledger/restrictions/${UUID.randomUUID()}").then().statusCode(400)
        given().contentType(ContentType.JSON).body(
            snapshot(UUID.randomUUID(), 1, source = "AML", tipping = "NONE") - "_id",
        )
            .put("/api/v1/ledger/restrictions/${UUID.randomUUID()}").then().statusCode(400)
    }

    @Test
    @TestSecurity(user = "viewer", roles = ["ROLE_VIEWER"])
    fun `a non-machine caller cannot enrol an account`() {
        val id = UUID.randomUUID()
        given().contentType(ContentType.JSON).body(legalHold(id, 1) - "_id")
            .put("/api/v1/ledger/restrictions/$id").then().statusCode(403)
    }

    // --- helpers --------------------------------------------------------------------------------

    data class Projection(val outcome: String, val accountRevision: Long)

    private fun put(body: Map<String, Any?>): Projection {
        val id = body["_id"]
        val json = given().contentType(ContentType.JSON).body(body - "_id")
            .put("/api/v1/ledger/restrictions/$id").then().statusCode(200).extract().jsonPath()
        return Projection(json.getString("outcome"), json.getLong("accountRevision"))
    }

    private fun accountScope() = mapOf("type" to "ACCOUNT", "id" to pocket)

    private fun legalHold(id: UUID, revision: Long, sha: String = "a") = snapshot(id, revision, sha = sha)

    private fun snapshot(
        id: UUID,
        revision: Long,
        source: String = "LEGAL",
        tipping: String = "NONE",
        disposition: String = "HOLD",
        sha: String = "a",
        amount: Map<String, Any?>? = mapOf("type" to "LIMITED", "value" to "1000.00", "currency" to "CZK"),
        scope: Map<String, Any?> = mapOf("type" to "POCKET", "id" to pocket, "currency" to "CZK"),
    ): Map<String, Any?> = mapOf(
        "_id" to id,
        "schemaVersion" to 1,
        "revision" to revision,
        "source" to source,
        "scope" to scope,
        "legalKind" to if (source == "LEGAL") "ENFORCEMENT" else null,
        "disposition" to disposition,
        "amount" to if (disposition == "HOLD") amount else null,
        "tippingOff" to tipping,
        "contentSha256" to sha.repeat(64),
    )

    private fun debit() = debitFor(pocket, settlement)

    fun debitFor(from: UUID, to: UUID): PostJournalCommand {
        val today = LocalDate.now()
        val amount = BigDecimal("20.00")
        val line = JournalLineRequest(
            glAccountId = UUID.fromString("a0000000-0000-0000-0000-000000000002"),
            side = JournalSide.DEBIT,
            amount = amount,
            currencyCode = "CZK",
            fxRate = null,
            baseAmount = amount,
            baseCurrencyCode = "CZK",
            subAccountId = from,
        )
        return PostJournalCommand(
            idempotencyKey = UUID.randomUUID().toString(),
            transactionId = UUID.randomUUID(),
            entryDate = today,
            valueDate = today,
            description = "Restriction fence fixture",
            lines = listOf(line, line.copy(side = JournalSide.CREDIT, subAccountId = to)),
            postedBy = UUID.randomUUID(),
        )
    }

    private fun reservation(command: PostJournalCommand, revision: Long): VerifiedDebitReservation {
        val expiry = Instant.now().plusSeconds(300)
        return VerifiedDebitReservation(
            accountId = pocket,
            transactionId = command.transactionId,
            amount = Money.of(BigDecimal("20.00"), "CZK"),
            accountRevision = revision,
            verificationRef = UUID.randomUUID(),
            actorPartyId = UUID.randomUUID(),
            reservationRef = UUID.randomUUID(),
            verificationExpiresAt = expiry,
            reservationExpiresAt = expiry,
        )
    }

    private fun assertDenied(command: PostJournalCommand) {
        assertThatThrownBy { post(command) }.isInstanceOf(LedgerConflictException::class.java)
            .hasMessageContaining("posting permit")
    }

    private fun <T> await(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        CoroutineScope(Dispatchers.Unconfined).async { block() }.asUni()
    }

    private fun post(command: PostJournalCommand): UUID = await { ledger.postJournal(command).id }

    private fun reverse(id: UUID): UUID =
        await { ledger.reverseJournal(ReverseJournalCommand(id, "fixture", UUID.randomUUID())).id }

    private fun journal(id: UUID) = await { ledger.getJournal(GetJournalQuery(id)) }

    private fun issue(command: PostJournalCommand, r: VerifiedDebitReservation) = await { issuer.issue(command, r) }

    private fun issueReversal(original: com.openbank.ledger.domain.model.JournalEntry, r: VerifiedDebitReservation) =
        await { issuer.issueReversal(original, r) }

    private fun explainExistenceCheck() = connection().use { db ->
        db.prepareStatement(
            "EXPLAIN (ANALYZE, FORMAT TEXT) SELECT CAST(account_id AS text) FROM ledger_restriction_account " +
                "WHERE account_id IN (?)",
        ).use { sql ->
            sql.setObject(1, pocket)
            val plan = sql.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            LOG.infof("restriction existence check plan:%n%s", plan.joinToString("\n"))
            assertThat(plan.first()).containsIgnoringCase("Index")
        }
    }

    private fun awaitAdvisoryWait(blocker: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        connection().use { observer ->
            observer.prepareStatement(
                "SELECT EXISTS (SELECT 1 FROM pg_locks WHERE locktype = 'advisory' " +
                    "AND NOT granted AND ? = ANY(pg_blocking_pids(pid)))",
            ).use { sql ->
                sql.setInt(1, blocker)
                fun waiting() = sql.executeQuery().use { it.next() && it.getBoolean(1) }
                while (System.nanoTime() < deadline && !waiting()) Thread.sleep(20)
                check(waiting()) { "Journal writer did not wait for the restriction lock" }
            }
        }
    }

    private fun backendPid(db: Connection): Int = db.createStatement().use { sql ->
        sql.executeQuery("SELECT pg_backend_pid()").use {
            check(it.next())
            it.getInt(1)
        }
    }

    private fun count(source: String, key: UUID): Long = connection().use { db ->
        db.prepareStatement("SELECT COUNT(*) FROM $source").use { sql ->
            sql.setObject(1, key)
            sql.executeQuery().use {
                check(it.next())
                it.getLong(1)
            }
        }
    }

    private fun connection(): Connection {
        val config = ConfigProvider.getConfig()
        return DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        )
    }

    /** Literal override; profiles load in another classloader, so no computed values here. */
    class LegalEnforcementOn : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> =
            mapOf("openbank.ledger.restriction.legal-enforcement-enabled" to "true")
    }

    private companion object {
        val LOG: Logger = Logger.getLogger(LedgerRestrictionFenceIT::class.java)
    }
}
