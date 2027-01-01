// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.integration

import com.openbank.interest.application.port.`in`.AccrueInterestUseCase
import com.openbank.interest.application.port.out.QueuedShadowInput
import com.openbank.interest.application.port.out.ShadowCompletion
import com.openbank.interest.domain.model.AccrualRequest
import com.openbank.interest.infrastructure.catalog.CatalogInterestSyncRepository
import com.openbank.interest.infrastructure.persistence.repository.ProductShadowQueueRepositoryImpl
import com.openbank.interest.infrastructure.scheduler.ProductShadowScheduler
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.uni
import io.vertx.core.Vertx
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Executor
import javax.sql.DataSource

/**
 * The interest product-IR shadow against the real schema (V21) and the real InterestService: an accrual
 * committed by the legacy path is enqueued AFTER its transaction, matched to the account's ADR-0341 pin,
 * verified (HMAC, %test) and re-decided by the IR. A revision whose IR says the same rate agrees; one whose
 * IR says another rate diverges, with both amounts on the queue row.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_interest_it")],
)
internal class ProductShadowPersistenceIT {
    @Inject lateinit var sync: CatalogInterestSyncRepository

    @Inject lateinit var accrue: AccrueInterestUseCase

    @Inject lateinit var scheduler: ProductShadowScheduler

    @Inject lateinit var queue: ProductShadowQueueRepositoryImpl

    @Inject lateinit var dataSource: DataSource

    private fun publishWithIr(irRate: String): String =
        SignedRevisionFixture.publish(sync, dataSource, irRate).specification.toString()

    private fun shadowRow(accrualId: UUID): Triple<String?, BigDecimal?, BigDecimal?> = dataSource.connection.use { c ->
        c.prepareStatement(
            "SELECT outcome, legacy_amount, ir_amount FROM interest_product_shadow_input " +
                "WHERE source_kind = 'ACCRUAL' AND source_id = ?",
        ).use { st ->
            st.setObject(1, accrualId)
            st.executeQuery().use { rs ->
                check(rs.next()) { "accrual $accrualId was never enqueued" }
                Triple(rs.getString(1), rs.getBigDecimal(2), rs.getBigDecimal(3))
            }
        }
    }

    @Test
    fun `a committed accrual is enqueued after its transaction and agrees, or diverges, with the pinned IR`() {
        val agreeing = publishWithIr("0.0300000000")
        val diverging = publishWithIr("0.0310000000")
        val date = LocalDate.of(2027, 3, 1)
        val a =
            onEventLoopUni {
                accrue.accrue(AccrualRequest(UUID.randomUUID(), agreeing, BigDecimal("1000.00"), "EUR", date))
            }
        val b =
            onEventLoopUni {
                accrue.accrue(AccrualRequest(UUID.randomUUID(), diverging, BigDecimal("1000.00"), "EUR", date))
            }

        // Drain until both are done: other IT classes' rows share this database and this queue.
        repeat(MAX_RUNS) { onEventLoop { scheduler.runOnce() } }

        assertThat(shadowRow(a.id)).isEqualTo(Triple("AGREED", BigDecimal("0.082192"), BigDecimal("0.082192")))
        val (outcome, legacy, ir) = shadowRow(b.id)
        assertThat(outcome).isEqualTo("DIVERGED")
        assertThat(legacy).isEqualByComparingTo("0.082192")
        // 1000 * round10(0.031 / 365) = 1000 * 0.0000849315
        assertThat(ir).isEqualByComparingTo("0.084932")

        // Idempotent intake: a second run enqueues neither accrual again.
        onEventLoop { scheduler.runOnce() }
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT count(*) FROM interest_product_shadow_input WHERE source_id IN (?, ?)").use {
                it.setObject(1, a.id)
                it.setObject(2, b.id)
                it.executeQuery().use { rs ->
                    rs.next()
                    assertThat(rs.getInt(1)).isEqualTo(2)
                }
            }
        }
    }

    @Test
    fun `an expired claim counts as an attempt and its worker can no longer write the row`() {
        val id = UUID.randomUUID()
        // The oldest row of the queue, so claim(1) takes exactly this one.
        sql(
            "INSERT INTO interest_product_shadow_input " +
                "(id, source_kind, source_id, status, attempts, next_attempt_at, created_at) VALUES " +
                "('$id', 'ACCRUAL', '${UUID.randomUUID()}', 'PENDING', 0, " +
                "'2000-01-01T00:00:00Z', '2000-01-01T00:00:00Z')",
        )
        val late = onEventLoop { queue.claim(1) }.single()
        assertThat(late.id).isEqualTo(id)
        assertThat(onEventLoop { queue.touch(late) }).isTrue()
        sql("UPDATE interest_product_shadow_input SET claimed_at = now() - interval '1 hour' WHERE id = '$id'")
        val holder = onEventLoop { queue.claim(1) }.single()
        assertThat(holder.id).isEqualTo(id)
        assertThat(holder.attempts).isEqualTo(late.attempts + 1)

        // While the new claim holds the row, and after it has finished it, the late worker changes nothing.
        assertLateWritesRefused(late)
        assertThat(onEventLoop { queue.complete(holder, ShadowCompletion("SOURCE_MISSING")) }).isTrue()
        assertLateWritesRefused(late)
        assertThat(onEventLoop { queue.retryLater(holder, "TRANSIENT_FAILURE") }).isFalse()
        dataSource.connection.use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT status, outcome FROM interest_product_shadow_input WHERE id = '$id'").use {
                    assertThat(it.next()).isTrue()
                    assertThat(listOf(it.getString(1), it.getString(2))).containsExactly("DONE", "SOURCE_MISSING")
                }
            }
        }
    }

    private fun assertLateWritesRefused(late: QueuedShadowInput) {
        assertThat(onEventLoop { queue.touch(late) }).isFalse()
        assertThat(onEventLoop { queue.retryLater(late, "TRANSIENT_FAILURE") }).isFalse()
        assertThat(onEventLoop { queue.complete(late, ShadowCompletion("AGREED")) }).isFalse()
    }

    private fun sql(statement: String) = dataSource.connection.use { c ->
        c.createStatement().use { assertThat(it.executeUpdate(statement)).isEqualTo(1) }
    }

    /**
     * Runs [block] the way Quarkus runs a `suspend` @Scheduled method: every resumption back on the Vert.x
     * context. `Dispatchers.Unconfined` resumed on whichever thread finished the last suspension, so after the
     * resolver's `withContext(Dispatchers.IO)` signature check the next reactive Panache call ran on an IO
     * thread with no Vert.x context and failed (CompositeException -> IR_EVALUATION_FAILED).
     */
    private fun <T> onEventLoop(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        val context = Vertx.currentContext()
        val onContext = Executor { command -> context.runOnContext { command.run() } }.asCoroutineDispatcher()
        uni(CoroutineScope(onContext)) { block() }
    }

    private fun <T> onEventLoopUni(work: () -> Uni<T>): T = VertxContextSupport.subscribeAndAwait(work)

    private companion object {
        const val MAX_RUNS = 3
    }
}
