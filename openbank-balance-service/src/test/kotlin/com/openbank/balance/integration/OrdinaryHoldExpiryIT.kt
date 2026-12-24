// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.integration

import com.openbank.balance.application.port.out.LedgerProjectionPort
import com.openbank.balance.application.usecase.LegalFundsService
import com.openbank.balance.domain.model.BalanceEventActors
import com.openbank.balance.infrastructure.schedule.OrdinaryHoldExpiryScheduler
import com.openbank.libs.observability.WorkflowLivenessMetrics
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.vertx.VertxContextSupport
import io.restassured.RestAssured.given
import io.smallrye.mutiny.coroutines.asUni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * Drives the real scheduler. A direct call would supply the Vert.x context the scheduler does not.
 */
@QuarkusTest
@QuarkusTestResource(com.openbank.balance.it.PostgresRedpandaTestResource::class)
@TestProfile(OrdinaryHoldExpiryIT.FastExpiryProfile::class)
@TestSecurity(user = "ordinary-hold-expiry", roles = ["ROLE_API"])
class OrdinaryHoldExpiryIT {
    class FastExpiryProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.scheduler.enabled" to "true",
            "openbank.balance.hold-expiry.every" to "2s",
            "openbank.reconciliation.cron" to "0 0 5 29 2 ?",
            "openbank.balance.value-date-roll.cron" to "0 0 5 29 2 ?",
            "openbank.outbox.dispatch-enabled" to "false",
        )
    }

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var projection: LedgerProjectionPort

    @Inject
    lateinit var registry: MeterRegistry

    @Test
    fun `the scheduler releases an expired ordinary hold once and leaves legal and undated holds`() {
        assertThat(
            registry.find(WorkflowLivenessMetrics.LAST_SUCCESS_AGE_SECONDS)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, OrdinaryHoldExpiryScheduler.WORKFLOW_NAME)
                .gauge(),
        ).isNotNull()

        val ordinary = UUID.randomUUID()
        val legal = UUID.randomUUID()
        val undated = UUID.randomUUID()
        seedPocket(ordinary)
        seedPocket(legal)
        seedPocket(undated)
        val ordinaryHold = place(ordinary, UUID.randomUUID().toString(), ttlSeconds = 60)
        val legalHold = place(
            legal,
            UUID.randomUUID().toString(),
            ttlSeconds = 60,
            reason = LegalFundsService.HOLD_DEBTOR,
        )
        val undatedHold = place(undated, UUID.randomUUID().toString(), ttlSeconds = null)
        backdate(ordinaryHold)
        backdate(legalHold)

        awaitReleased(ordinaryHold)
        assertThat(releasedAt(ordinaryHold)).isNotNull()
        assertThat(reserved(ordinary)).isEqualByComparingTo(BigDecimal.ZERO)
        assertThat(available(ordinary)).isEqualByComparingTo(BigDecimal("200"))
        assertThat(releasedEvents(ordinary)).isEqualTo(1)

        Thread.sleep(3_000)
        assertThat(releasedEvents(ordinary)).isEqualTo(1)
        assertThat(releasedAt(legalHold)).isNull()
        assertThat(reserved(legal)).isEqualByComparingTo(BigDecimal("100"))
        assertThat(releasedAt(undatedHold)).isNull()
        assertThat(reserved(undated)).isEqualByComparingTo(BigDecimal("100"))
    }

    @Test
    fun `an expired synthetic hold stays reserved and does not block an ordinary expiry`() {
        val ordinary = UUID.randomUUID()
        val synthetic = UUID.randomUUID()
        seedPocket(ordinary)
        seedPocket(synthetic)
        val ordinaryHold = place(ordinary, UUID.randomUUID().toString(), ttlSeconds = 60)
        val syntheticHold = place(synthetic, UUID.randomUUID().toString(), ttlSeconds = 60)
        markSynthetic(syntheticHold)
        backdate(ordinaryHold)
        backdate(syntheticHold)

        awaitReleased(ordinaryHold)
        assertThat(releasedAt(ordinaryHold)).isNotNull()
        assertThat(reserved(ordinary)).isEqualByComparingTo(BigDecimal.ZERO)
        Thread.sleep(3_000)
        assertThat(releasedAt(syntheticHold)).isNull()
        assertThat(reserved(synthetic)).isEqualByComparingTo(BigDecimal("100"))
    }

    @Test
    fun `expiry and ledger cover consumption release the same hold once`() {
        val account = UUID.randomUUID()
        seedPocket(account)
        val transactionId = UUID.randomUUID()
        val holdId = place(account, transactionId.toString(), ttlSeconds = 60)
        backdate(holdId)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val booked = executor.submit {
                onContext {
                    projection.applyBookedDelta(
                        journalEntryId = UUID.randomUUID(),
                        accountId = account,
                        currency = "CZK",
                        delta = BigDecimal("-100"),
                        transactionId = transactionId,
                        entryDate = LocalDate.now(),
                        actorId = BalanceEventActors.LEDGER_PROJECTION,
                    )
                }
            }
            awaitReleased(holdId)
            booked.get(15, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
        assertThat(releasedAt(holdId)).isNotNull()
        assertThat(reserved(account)).isEqualByComparingTo(BigDecimal.ZERO)
        assertThat(booked(account)).isEqualByComparingTo(BigDecimal("100"))
        assertThat(available(account)).isEqualByComparingTo(BigDecimal("100"))
        assertThat(releasedEvents(account)).isEqualTo(1)
    }

    private fun seedPocket(account: UUID) {
        given().contentType("application/json").body(mapOf("currency" to "CZK", "initialAmount" to "200"))
            .post("/api/v1/balances/$account/initialize").then().statusCode(201)
    }

    private fun place(account: UUID, reference: String, ttlSeconds: Long?, reason: String = "expiry"): UUID {
        val body = mutableMapOf<String, Any>(
            "currency" to "CZK",
            "amount" to "100",
            "reason" to reason,
            "referenceId" to reference,
        )
        if (ttlSeconds != null) body["ttlSeconds"] = ttlSeconds
        val id = given().contentType("application/json").body(body)
            .post("/api/v1/balances/$account/holds").then().statusCode(201).extract().path<String>("id")
        return UUID.fromString(id)
    }

    private fun markSynthetic(holdId: UUID) = dataSource.connection.use { conn ->
        conn.prepareStatement("UPDATE balance_holds SET synthetic = true WHERE hold_id = ?")
            .use { ps ->
                ps.setObject(1, holdId)
                assertThat(ps.executeUpdate()).isEqualTo(1)
            }
    }

    private fun backdate(holdId: UUID) = dataSource.connection.use { conn ->
        conn.prepareStatement("UPDATE balance_holds SET expires_at = now() - interval '1 day' WHERE hold_id = ?")
            .use { ps ->
                ps.setObject(1, holdId)
                assertThat(ps.executeUpdate()).isEqualTo(1)
            }
    }

    private fun awaitReleased(holdId: UUID) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (System.nanoTime() < deadline) {
            if (releasedAt(holdId) != null) return
            Thread.sleep(100)
        }
        error("hold $holdId was not released by the scheduler")
    }

    private fun releasedAt(holdId: UUID) = dataSource.connection.use { conn ->
        conn.prepareStatement("SELECT released_at FROM balance_holds WHERE hold_id = ?").use { ps ->
            ps.setObject(1, holdId)
            ps.executeQuery().use { rs ->
                check(rs.next())
                rs.getTimestamp(1)
            }
        }
    }

    private fun reserved(account: UUID) = amount(account, "reserved_amount")
    private fun available(account: UUID) = amount(account, "available_amount")
    private fun booked(account: UUID) = amount(account, "booked_amount")

    private fun amount(account: UUID, column: String): BigDecimal = dataSource.connection.use { conn ->
        conn.prepareStatement("SELECT $column FROM balances WHERE account_id = ?").use { ps ->
            ps.setObject(1, account)
            ps.executeQuery().use { rs ->
                check(rs.next())
                rs.getBigDecimal(1)
            }
        }
    }

    private fun releasedEvents(account: UUID): Int = dataSource.connection.use { conn ->
        conn.prepareStatement(
            "SELECT count(*) FROM balance_outbox WHERE aggregate_id = ? AND event_type = 'HOLD_RELEASED'",
        ).use { ps ->
            ps.setObject(1, account)
            ps.executeQuery().use { rs ->
                check(rs.next())
                rs.getInt(1)
            }
        }
    }

    private fun <T> onContext(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        CoroutineScope(Dispatchers.Unconfined).async { block() }.asUni()
    }
}
