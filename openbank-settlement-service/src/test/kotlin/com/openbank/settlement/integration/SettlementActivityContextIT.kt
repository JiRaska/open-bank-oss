// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.settlement.integration

import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.audit.AuditEventPublisher
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.settlement.application.port.out.CreditPort
import com.openbank.settlement.application.port.out.DebitPort
import com.openbank.settlement.application.port.out.LedgerJournalLookupPort
import com.openbank.settlement.application.port.out.LedgerPort
import com.openbank.settlement.application.port.out.ReverseCreditPort
import com.openbank.settlement.application.port.out.ReverseDebitPort
import com.openbank.settlement.application.port.out.SettlementCoverPort
import com.openbank.settlement.application.port.out.SettlementMetricsPort
import com.openbank.settlement.application.port.out.SettlementRepository
import com.openbank.settlement.application.workflow.LedgerSettlementActivitiesImpl
import com.openbank.settlement.application.workflow.SettlementActivities
import com.openbank.settlement.application.workflow.SettlementActivitiesImpl
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.asUni
import io.vertx.core.Vertx
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.future.await
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * #18759: an activity whose balance or ledger call answers on a foreign thread must still commit the
 * status write that follows. Each activity runs once, from a plain thread as Temporal does it, against
 * real Postgres: through the production bridge, and (the negative control) through the
 * `Dispatchers.Unconfined` bridge it replaced, which must fail at that write and leave the row as it was.
 *
 * Activities are called directly, never through a workflow, so no retry can hide a failed attempt.
 */
@QuarkusTest
@QuarkusTestResource(
    PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_settlement_it")],
)
class SettlementActivityContextIT {

    @Inject
    lateinit var repository: SettlementRepository

    @Inject
    lateinit var audit: AuditEventPublisher

    @Inject
    lateinit var metrics: SettlementMetricsPort

    @Inject
    lateinit var dataSource: DataSource

    /** Movements that reached the other service, in order. */
    private val movements = CopyOnWriteArrayList<String>()

    @Test
    fun `each forward movement that answers on a foreign thread is recorded in one attempt`() {
        val id = settlement("PENDING")
        val activities = activities()

        onWorkerThread { activities.debitPayer(id) }
        assertThat(status(id)).isEqualTo("DEBITED")
        onWorkerThread { activities.creditPayee(id) }
        assertThat(status(id)).isEqualTo("CREDITED")
        onWorkerThread { activities.bookToLedger(id) }
        assertThat(status(id)).isEqualTo("BOOKED")

        assertThat(movements).containsExactly("debit", "credit", "book")
    }

    /** The negative control of the test above: money moved, and the row does not say so. */
    @Test
    fun `the Unconfined bridge loses the status of the same movements`() {
        losesTheStatus("PENDING", "debit") { debitPayer(it) }
        losesTheStatus("DEBITED", "credit") { creditPayee(it) }
        losesTheStatus("CREDITED", "book") { bookToLedger(it) }
    }

    @Test
    fun `a reversal refused on a foreign thread is recorded as REVERSAL_FAILED`() {
        val id = settlement("DEBITED")

        assertThatThrownBy { onWorkerThread { activities().reverseDebit(id) } }.hasMessageContaining(REFUSED)

        assertThat(movements).containsExactly("reverse-debit")
        assertThat(status(id)).isEqualTo("REVERSAL_FAILED")
    }

    @Test
    fun `the Unconfined bridge leaves the same refused reversal unrecorded`() {
        losesTheStatus("DEBITED", "reverse-debit") { reverseDebit(it) }
    }

    /**
     * Cover is not followed by a write today: the audit publisher only logs. A publisher that touches
     * the database must still find the context the activity started on.
     */
    @Test
    fun `an audit publisher that reads the database works after cover answers on a foreign thread`() {
        val id = settlement("PENDING")

        onWorkerThread { coverActivities(unconfined = false).reserveSettlementCover(id) }
        assertThat(movements).containsExactly("reserve", "audit:PENDING")

        movements.clear()
        assertThatThrownBy { onWorkerThread { coverActivities(unconfined = true).reserveSettlementCover(id) } }
            .isInstanceOf(IllegalStateException::class.java).hasMessageContaining(NO_CONTEXT)
        assertThat(movements).containsExactly("reserve")
    }

    private fun losesTheStatus(before: String, movement: String, activity: SettlementActivities.(UUID) -> Unit) {
        movements.clear()
        val id = settlement(before)

        assertThatThrownBy { onWorkerThread { activities(unconfined = true).activity(id) } }
            .isInstanceOf(IllegalStateException::class.java).hasMessageContaining(NO_CONTEXT)

        assertThat(movements).describedAs("it failed at the write, after the movement").containsExactly(movement)
        assertThat(status(id)).isEqualTo(before)
    }

    /** The real activities over the real repository; every other service answers from a plain thread. */
    private fun activities(unconfined: Boolean = false): SettlementActivitiesImpl = object : SettlementActivitiesImpl(
        settlementRepository = repository,
        debitPort = object : DebitPort {
            override suspend fun debit(settlementId: UUID) = answeredOnForeignThread("debit")
        },
        creditPort = object : CreditPort {
            override suspend fun credit(settlementId: UUID) = answeredOnForeignThread("credit")
        },
        ledgerPort = object : LedgerPort {
            override suspend fun book(settlementId: UUID) = answeredOnForeignThread("book")
        },
        auditPublisher = audit,
        reverseDebitPort = object : ReverseDebitPort {
            override suspend fun reverseDebit(settlementId: UUID) =
                answeredOnForeignThread("reverse-debit", IllegalArgumentException(REFUSED))
        },
        reverseCreditPort = object : ReverseCreditPort {
            override suspend fun reverseCredit(settlementId: UUID) = error("not used")
        },
        metrics = metrics,
        ledgerJournalLookupPort = object : LedgerJournalLookupPort {
            override suspend fun countJournalsForSettlement(settlementId: UUID): Int = error("not used")
        },
    ) {
        override fun <T> runOnVertxContext(block: suspend () -> T): T =
            if (unconfined) unconfinedBridge(block) else super.runOnVertxContext(block)
    }

    private fun coverActivities(unconfined: Boolean): LedgerSettlementActivitiesImpl =
        object : LedgerSettlementActivitiesImpl(
            cover = object : SettlementCoverPort {
                override suspend fun reservePayer(id: UUID) = answeredOnForeignThread("reserve")
            },
            repository = repository,
            metrics = metrics,
            audit = object : AuditEventPublisher {
                override suspend fun publish(event: AuditEvent) {
                    val row = checkNotNull(repository.findById(UUID.fromString(event.resourceId)))
                    movements += "audit:${row.status}"
                }
            },
        ) {
            override fun <T> runOnVertxContext(block: suspend () -> T): T =
                if (unconfined) unconfinedBridge(block) else super.runOnVertxContext(block)
        }

    private suspend fun answeredOnForeignThread(movement: String, failure: Exception? = null) {
        movements += movement
        val answer = CompletableFuture<Unit>()
        Thread({
            Thread.sleep(ANSWER_DELAY_MS)
            if (failure == null) answer.complete(Unit) else answer.completeExceptionally(failure)
        }, "foreign-answer").start()
        answer.await()
    }

    /** The bridge both activity classes used before #18759, verbatim. */
    private fun <T> unconfinedBridge(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { CoroutineScope(Dispatchers.Unconfined).async { block() }.asUni() }

    /** Runs [block] as a Temporal activity thread does: a plain thread with no Vert.x context. */
    private fun <T> onWorkerThread(block: () -> T): T {
        val result = CompletableFuture<T>()
        Thread({
            runCatching {
                check(Vertx.currentContext() == null) { "the worker thread must not carry a Vert.x context" }
                block()
            }.fold(result::complete, result::completeExceptionally)
        }, "temporal-activity-like-worker").start()
        return try {
            result.get(WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }
    }

    // ---- committed rows, written and read over plain JDBC ----

    private fun settlement(status: String): UUID {
        val id = UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO settlements (id, payer_account_id, payee_account_id, amount, currency, status, " +
                    "created_at, updated_at) VALUES (?, ?, ?, ?, 'CZK', ?, now(), now())",
            ).use { insert ->
                insert.setObject(1, id)
                insert.setObject(2, UUID.randomUUID())
                insert.setObject(3, UUID.randomUUID())
                insert.setBigDecimal(4, BigDecimal("125.50"))
                insert.setString(5, status)
                assertThat(insert.executeUpdate()).isEqualTo(1)
            }
        }
        return id
    }

    private fun status(id: UUID): String = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT status FROM settlements WHERE id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows ->
                check(rows.next())
                rows.getString(1)
            }
        }
    }

    private companion object {
        const val NO_CONTEXT = "No current Vertx context"
        const val REFUSED = "refused by balance-service"
        const val ANSWER_DELAY_MS = 100L
        const val WAIT_SECONDS = 30L
    }
}
