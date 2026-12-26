// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.integration

import com.openbank.balance.application.port.out.BalanceEventPublisher
import com.openbank.balance.application.port.out.LedgerProjectionPort
import com.openbank.balance.domain.model.BalanceEvent
import com.openbank.balance.domain.model.BalanceEventActors
import com.openbank.balance.infrastructure.kafka.OutboxBalanceEventPublisher
import com.openbank.balance.it.PostgresRedpandaTestResource
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.observability.WorkflowLivenessMetrics
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.scheduler.Scheduler
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.uni
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * A job that fails after a write under the cluster lock must leave no committed write behind.
 * Driven through the real cron: a direct call would supply the Vert.x context the scheduler does not.
 */
@QuarkusTest
@QuarkusTestResource(PostgresRedpandaTestResource::class)
@TestProfile(ValueDateRollRollbackIT.FailingRollProfile::class)
class ValueDateRollRollbackIT {

    class FailingRollProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.scheduler.enabled" to "true",
            // Resumed after seeding: a tick that finds nothing to announce would record a success.
            "quarkus.scheduler.start-mode" to "halted",
            "openbank.balance.value-date-roll.cron" to "*/2 * * * * ?",
            "openbank.reconciliation.cron" to "0 0 5 29 2 ?",
            "openbank.outbox.dispatch-enabled" to "false",
        )

        override fun getEnabledAlternatives(): MutableSet<Class<*>> = mutableSetOf(FailAfterWritePublisher::class.java)
    }

    /** Writes the real outbox row, then fails while [failing] is set. */
    @Alternative
    @ApplicationScoped
    class FailAfterWritePublisher(private val outbox: OutboxBalanceEventPublisher) : BalanceEventPublisher {
        override suspend fun publish(event: BalanceEvent) {
            outbox.publish(event)
            writes.incrementAndGet()
            check(!failing.get()) { "failure after the outbox write" }
        }

        companion object {
            val failing = AtomicBoolean(true)
            val writes = AtomicInteger(0)
        }
    }

    @Inject
    lateinit var scheduler: Scheduler

    @Inject
    lateinit var projection: LedgerProjectionPort

    @Inject
    lateinit var accountingClock: AccountingClock

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var registry: MeterRegistry

    @Test
    fun `a roll that fails after a write commits nothing and records no success`() {
        val account = UUID.randomUUID()
        VertxContextSupport.subscribeAndAwait {
            uni(CoroutineScope(Dispatchers.Unconfined)) {
                projection.applyBookedDelta(
                    journalEntryId = UUID.randomUUID(),
                    accountId = account,
                    currency = "CZK",
                    delta = BigDecimal("2000.00"),
                    transactionId = UUID.randomUUID(),
                    entryDate = accountingClock.today(),
                    actorId = BalanceEventActors.LEDGER_PROJECTION,
                )
            }
        }

        scheduler.resume()

        // Ticks never overlap (SKIP), so a second write means the first tick's transaction has ended.
        assertThat(await { FailAfterWritePublisher.writes.get() >= 2 }).describedAs("two failing ticks ran").isTrue()
        assertThat(rollEvents(account)).describedAs("announcements committed by failed ticks").isZero()
        assertThat(successRecorded()).isEqualTo(0.0)

        // Positive control: the same path commits and records success once nothing fails.
        FailAfterWritePublisher.failing.set(false)
        assertThat(await { rollEvents(account) > 0 && successRecorded() == 1.0 }).isTrue()
    }

    private fun await(ready: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + BUDGET_NANOS
        while (System.nanoTime() < deadline) {
            if (ready()) return true
            Thread.sleep(POLL_INTERVAL_MILLIS)
        }
        return ready()
    }

    private fun rollEvents(account: UUID): Int = dataSource.connection.use { conn ->
        conn.prepareStatement(
            "SELECT count(*) FROM balance_outbox WHERE aggregate_id = ? AND payload::text LIKE ?",
        ).use { ps ->
            ps.setObject(1, account)
            ps.setString(2, "%${BalanceEventActors.VALUE_DATE_ROLL}%")
            ps.executeQuery().use { rs ->
                check(rs.next())
                rs.getInt(1)
            }
        }
    }

    private fun successRecorded(): Double? = registry
        .find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "balance-value-date-roll")
        .gauge()
        ?.value()

    private companion object {
        const val BUDGET_NANOS = 60_000_000_000L
        const val POLL_INTERVAL_MILLIS = 100L
    }
}
