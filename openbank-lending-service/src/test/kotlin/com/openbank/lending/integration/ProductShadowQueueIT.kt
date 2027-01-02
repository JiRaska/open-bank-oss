// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.integration

import com.openbank.lending.application.port.out.ErasedFacts
import com.openbank.lending.application.port.out.RepaymentShadowCompletion
import com.openbank.lending.domain.model.ComponentAmounts
import com.openbank.lending.domain.model.LegacyRepaymentDecision
import com.openbank.lending.domain.model.ProductIrPin
import com.openbank.lending.domain.model.RepaymentShadowInput
import com.openbank.lending.domain.model.RepaymentSource
import com.openbank.lending.infrastructure.persistence.repository.ProductShadowQueueRepositoryImpl
import com.openbank.lending.shadow.ShadowFixtures
import com.openbank.lending.shadow.ShadowLoans
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import javax.sql.DataSource

/**
 * The shadow queue against the real schema (V44): claims are fenced, finished rows are deleted in bounded
 * steps, and one refusal is one row. `%test` leaves the comparator's schedule off, so only this test claims.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_lending_it")],
)
class ProductShadowQueueIT {
    @Inject lateinit var queue: ProductShadowQueueRepositoryImpl

    @Inject lateinit var db: DataSource

    private val rows by lazy { ShadowLoans(db) }

    @BeforeEach
    fun emptyQueue() {
        rows.sql("DELETE FROM lending_product_shadow_input")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onEventLoop(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { uni(CoroutineScope(Dispatchers.Unconfined)) { block() } }

    private fun refusal(pin: ProductIrPin? = null) = RepaymentShadowInput(
        id = UUID.randomUUID(),
        loanId = UUID.randomUUID(),
        repaymentId = null,
        source = RepaymentSource.AMOUNT,
        pin = pin,
        businessDate = LocalDate.parse("2026-03-10"),
        currency = "EUR",
        // The largest amount lending itself can hold.
        amount = BigDecimal("999999999999999999.99"),
        due = ComponentAmounts(BigDecimal("0.00"), BigDecimal("0.00"), BigDecimal("3.00"), BigDecimal("100.00")),
        decision = LegacyRepaymentDecision.ExceedsDue,
    )

    private fun store(input: RepaymentShadowInput = refusal()): RepaymentShadowInput =
        input.also { assertThat(onEventLoop { queue.enqueue(it).awaitSuspending() }).isTrue() }

    private fun expireLease() =
        rows.sql("UPDATE lending_product_shadow_input SET claimed_at = now() - interval '1 day'")

    private fun state() = rows.rows(
        "SELECT concat_ws('|', status, attempts, outcome, claim_token IS NULL) FROM lending_product_shadow_input",
    )

    @Test
    fun `a claim that was taken over can write nothing, neither before nor after the row is finished`() {
        store()
        val late = onEventLoop { queue.claim(10) }.single()
        expireLease()
        val holder = onEventLoop { queue.claim(10) }.single()

        assertThat(holder.attempts).describedAs("a stale claim is an attempt").isEqualTo(1)
        assertThat(holder.claimToken).isNotEqualTo(late.claimToken)
        assertThat(onEventLoop { queue.touch(late) }).isFalse()
        assertThat(onEventLoop { queue.complete(late, RepaymentShadowCompletion("DIVERGED", true)) }).isFalse()
        assertThat(onEventLoop { queue.retryLater(late, "TRANSIENT_FAILURE") }).isFalse()

        assertThat(onEventLoop { queue.touch(holder) }).isTrue()
        assertThat(onEventLoop { queue.complete(holder, RepaymentShadowCompletion("AGREED", true)) }).isTrue()
        assertThat(onEventLoop { queue.complete(late, RepaymentShadowCompletion("DIVERGED", false)) }).isFalse()
        assertThat(onEventLoop { queue.retryLater(late, "TRANSIENT_FAILURE") }).isFalse()
        assertThat(onEventLoop { queue.retryLater(holder, "TRANSIENT_FAILURE") }).isFalse()
        assertThat(state()).containsExactly("DONE|1|AGREED|t")
    }

    @Test
    fun `a renewed lease is not offered again and a retry waits`() {
        store()
        val item = onEventLoop { queue.claim(10) }.single()
        expireLease()
        assertThat(onEventLoop { queue.touch(item) }).isTrue()
        assertThat(onEventLoop { queue.claim(10) }).isEmpty()

        assertThat(onEventLoop { queue.retryLater(item, "VERIFIER_UNAVAILABLE") }).isTrue()
        assertThat(onEventLoop { queue.claim(10) }).isEmpty()
        assertThat(state()).containsExactly("PENDING|1|VERIFIER_UNAVAILABLE|t")
    }

    @Test
    fun `an erasure ends the claim it closes`() {
        store()
        val late = onEventLoop { queue.claim(10) }.single()
        expireLease()
        rows.sql("UPDATE lending_product_shadow_input SET created_at = now() - interval '31 days'")
        assertThat(onEventLoop { queue.eraseExpiredFacts(Duration.ofDays(30), 10) }).isEqualTo(ErasedFacts(1, 1))

        assertThat(onEventLoop { queue.complete(late, RepaymentShadowCompletion("AGREED", true)) }).isFalse()
        assertThat(state()).containsExactly("DONE|0|FACTS_EXPIRED|t")
    }

    @Test
    fun `erasing the amounts of a finished input closes nothing`() {
        store()
        val item = onEventLoop { queue.claim(10) }.single()
        assertThat(onEventLoop { queue.complete(item, RepaymentShadowCompletion("DIVERGED", false)) }).isTrue()
        rows.sql("UPDATE lending_product_shadow_input SET created_at = now() - interval '31 days'")

        assertThat(onEventLoop { queue.eraseExpiredFacts(Duration.ofDays(30), 10) }).isEqualTo(ErasedFacts(1, 0))
        assertThat(state()).containsExactly("DONE|0|DIVERGED|t")
    }

    @Test
    fun `the same refusal stored twice at once is one row, and reads back as it was`() {
        listOf(null, ShadowFixtures.pin(ShadowFixtures.signed(UUID.randomUUID())), ProductIrPin.INCOMPLETE).forEach {
            rows.sql("DELETE FROM lending_product_shadow_input")
            val input = refusal(it)
            val stored = List(4) {
                CompletableFuture.supplyAsync { onEventLoop { queue.enqueue(input).awaitSuspending() } }
            }.map { answer -> answer.get() }

            assertThat(stored.count { new -> new }).isEqualTo(1)
            assertThat(onEventLoop { queue.claim(10) }.map { row -> row.input }).containsExactly(input)
        }
    }

    @Test
    fun `only old finished rows are deleted, a bounded number at a time`() {
        repeat(5) { store() }
        val items = onEventLoop { queue.claim(10) }
        items.take(4).forEach { item ->
            onEventLoop { queue.complete(item, RepaymentShadowCompletion("DIVERGED", false)) }
        }
        val old = items.take(3).map { it.id }
        old.forEach {
            rows.sql(
                "UPDATE lending_product_shadow_input SET completed_at = now() - interval '181 days' WHERE id = ?",
                it,
            )
        }
        // Unfinished rows are never deleted, however old.
        rows.sql(
            "UPDATE lending_product_shadow_input SET created_at = now() - interval '400 days' WHERE id = ?",
            items.last().id,
        )

        assertThat(onEventLoop { queue.purgeFinished(Duration.ofDays(180), 2) }).isEqualTo(2)
        assertThat(onEventLoop { queue.purgeFinished(Duration.ofDays(180), 2) }).isEqualTo(1)
        assertThat(onEventLoop { queue.purgeFinished(Duration.ofDays(180), 2) }).isZero()
        assertThat(rows.rows("SELECT id::text FROM lending_product_shadow_input"))
            .containsExactlyInAnyOrderElementsOf(items.drop(3).map { it.id.toString() })
    }
}
