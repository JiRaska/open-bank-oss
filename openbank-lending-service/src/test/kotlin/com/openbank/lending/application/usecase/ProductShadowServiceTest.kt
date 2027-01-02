// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.ErasedFacts
import com.openbank.lending.domain.model.ComponentAmounts
import com.openbank.lending.domain.model.LegacyRepaymentDecision
import com.openbank.lending.domain.model.RepaymentShadowInput
import com.openbank.lending.domain.model.RepaymentSource
import com.openbank.lending.infrastructure.persistence.repository.ProductShadowQueueRepositoryImpl
import com.openbank.lending.shadow.FakeRevisionCatalog
import com.openbank.lending.shadow.InMemoryRevisionCopies
import com.openbank.lending.shadow.InMemoryShadowQueue
import com.openbank.lending.shadow.ShadowFixtures
import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.productrevision.IrSignatureVerifierPort
import com.openbank.libs.productrevision.shadow.ProductShadowRecorder
import com.openbank.libs.security.FieldProtectionException
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.io.IOException
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDate
import java.util.UUID

private const val LAST_LOST = "openbank_product_shadow_last_evidence_lost_timestamp_seconds"

/** What a failure, a lost claim and a failed write do to an input and to the metrics (ADR-0352 phase 3). */
class ProductShadowServiceTest {
    private val meters = SimpleMeterRegistry()
    private val queue = InMemoryShadowQueue()
    private val copies = InMemoryRevisionCopies()
    private val catalog = FakeRevisionCatalog()

    /** 3.00 of interest and 100.00 of principal were due; lending put 1.00 of 4.00 on the principal. */
    private fun enqueue(): UUID {
        val copy = ShadowFixtures.signed(UUID.randomUUID()).also { catalog.revisions[it.identity.revisionId] = it }
        val input = RepaymentShadowInput(
            id = UUID.randomUUID(),
            loanId = UUID.randomUUID(),
            repaymentId = UUID.randomUUID(),
            source = RepaymentSource.AMOUNT,
            pin = ShadowFixtures.pin(copy),
            businessDate = LocalDate.parse("2026-03-10"),
            currency = "EUR",
            amount = BigDecimal("4.00"),
            due = amounts("3.00", "100.00"),
            decision = LegacyRepaymentDecision.Split(amounts("3.00", "1.00")),
        )
        queue.enqueue(input).await().indefinitely()
        return input.id
    }

    private fun amounts(interest: String, principal: String) =
        ComponentAmounts(BigDecimal("0.00"), BigDecimal("0.00"), BigDecimal(interest), BigDecimal(principal))

    private fun service(verifier: IrSignatureVerifierPort = ShadowFixtures.signer, maxAttempts: Int = 3) =
        ProductShadowService(
            queue,
            VerifiedRevisionResolver(copies, catalog, verifier),
            RepaymentShadowComparator(ProductInterpreter(FinanceProductArithmetic)),
            ProductShadowRecorder(meters, SHADOW_CONSUMER),
            meters,
            maxAttempts,
        )

    private fun run(service: ProductShadowService = service()): Int = runBlocking { service.runOnce(100) }

    private fun outcomes() = queue.completed.values.map { it.outcome }

    private fun count(name: String, vararg tags: String): Double =
        meters.find(name).tags(*tags).counters().sumOf { it.count() }

    private fun compared() = count(ProductShadowRecorder.COMPARED)

    private fun notComparable(reason: String) = count(ProductShadowRecorder.NOT_COMPARABLE, "reason", reason)

    /** Unix time the evidence was last lost for [cause]; fails if the series is absent (absent is not 0). */
    private fun lastLost(cause: String): Double {
        val gauge = meters.find(LAST_LOST).tags("cause", cause).gauge()
        assertThat(gauge).describedAs("evidence lost series for %s", cause).isNotNull()
        return gauge!!.value()
    }

    @Test
    fun `an erasure is a loss only when it closed an input without a verdict`() {
        val service = service()
        fun lost() = meters.get(LAST_LOST).tags("cause", "facts_expired").gauge().value()

        queue.erased = ErasedFacts(rows = 5, unfinished = 0)
        assertThat(runBlocking { service.eraseExpiredFacts(Duration.ofDays(30), 10) }).isEqualTo(5)
        assertThat(lost()).isZero()

        queue.erased = ErasedFacts(rows = 5, unfinished = 1)
        assertThat(runBlocking { service.eraseExpiredFacts(Duration.ofDays(30), 10) }).isEqualTo(5)
        assertThat(lost()).isPositive()
    }

    @Test
    fun `every series the alert rules read is registered at zero before the first input`() {
        service()

        assertThat(meters.find(ProductShadowRecorder.INPUTS).counters().map { it.count() }).containsExactly(0.0)
        assertThat(meters.find(ProductShadowRecorder.NOT_COMPARABLE).counters().map { it.id.getTag("reason") })
            .containsExactlyInAnyOrder(
                "no_ir",
                "revision_unavailable",
                "verification_disabled",
                "verification_failed",
                "verifier_unavailable",
                "rule_unmapped",
                "ir_evaluation_failed",
                "input_unknown",
                "ir_fact_unsupported",
                "pin_unknown",
                "out_of_scope",
                "pin_incomplete",
                "processing_failed",
            )
        assertThat(meters.find(ProductShadowRecorder.NOT_COMPARABLE).counters().sumOf { it.count() }).isZero()
        assertThat(meters.find(ProductShadowRecorder.RETRIED).counters().map { it.id.getTag("reason") to it.count() })
            .containsExactlyInAnyOrder(
                "revision_unavailable" to 0.0,
                "verifier_unavailable" to 0.0,
                "transient_failure" to 0.0,
            )
        val losses = meters.find(LAST_LOST).gauges()
        assertThat(losses.map { it.id.getTag("cause") to it.value() }).containsExactlyInAnyOrder(
            "claim_exhausted" to 0.0,
            "facts_expired" to 0.0,
            "persist_failed" to 0.0,
            "lost_lease" to 0.0,
            "revision_unavailable_exhausted" to 0.0,
            "verifier_unavailable_exhausted" to 0.0,
            "transient_failure_exhausted" to 0.0,
        )
    }

    // --- what is retried -----------------------------------------------------------------------------

    @Test
    fun `a verifier that cannot log in is unavailable, retried, and compared once it answers`() {
        enqueue()
        var down = true
        val verifier = IrSignatureVerifierPort { identity, signature ->
            if (down) throw FieldProtectionException("OpenBao kubernetes-auth login failed: HTTP 503")
            ShadowFixtures.signer.verify(identity, signature)
        }

        run(service(verifier))
        assertThat(queue.retried).containsExactly("VERIFIER_UNAVAILABLE")
        assertThat(outcomes()).isEmpty()
        assertThat(count(ProductShadowRecorder.RETRIED, "reason", "verifier_unavailable")).isEqualTo(1.0)

        down = false
        run(service(verifier))
        assertThat(outcomes()).containsExactly("AGREED")
        assertThat(compared()).isEqualTo(1.0)
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE)).describedAs("only a final outcome counts").isZero()
    }

    @Test
    fun `a verifier that stays unavailable is not comparable once, at the last attempt`() {
        enqueue()
        val service = service({ _, _ -> throw FieldProtectionException("no login") })
        repeat(5) { run(service) }

        assertThat(queue.retried).hasSize(2)
        assertThat(outcomes()).containsExactly("VERIFIER_UNAVAILABLE_EXHAUSTED")
        assertThat(lastLost("verifier_unavailable_exhausted")).isPositive()
        assertThat(notComparable("verifier_unavailable")).isEqualTo(1.0)
        assertThat(count(ProductShadowRecorder.RETRIED)).isEqualTo(2.0)
        assertThat(compared()).isZero()
    }

    @Test
    fun `a copy that cannot be stored is retried and says nothing about the IR`() {
        enqueue()
        copies.storeFailure = IllegalStateException("no connection")
        run()

        assertThat(queue.retried).containsExactly("TRANSIENT_FAILURE")
        assertThat(outcomes()).isEmpty()

        copies.storeFailure = null
        run()
        assertThat(outcomes()).containsExactly("AGREED")
    }

    @Test
    fun `a checked exception is an attempt and does not stop the batch`() {
        val broken = enqueue()
        val brokenRevision = queue.pending.getValue(broken).input!!.pin!!.identity!!.revisionId
        val copy = catalog.revisions.remove(brokenRevision)!!
        enqueue().also { other ->
            val revision = queue.pending.getValue(other).input!!.pin!!.identity!!.revisionId
            copies.rows[revision] = catalog.revisions.getValue(revision)
        }
        catalog.failure = IOException("connection reset")
        val service = service()
        run(service)

        assertThat(queue.retried).containsExactly("TRANSIENT_FAILURE")
        assertThat(outcomes()).containsExactly("AGREED")

        repeat(2) { run(service) }
        assertThat(queue.completed.getValue(broken).outcome).isEqualTo("TRANSIENT_FAILURE_EXHAUSTED")
        assertThat(notComparable("processing_failed")).isEqualTo(1.0)
        assertThat(copies.rows).doesNotContainKey(copy.identity.revisionId)
    }

    @Test
    fun `cancellation and errors are not outcomes`() {
        listOf(CancellationException("stop"), StackOverflowError()).forEach { fatal ->
            enqueue()
            assertThatThrownBy { run(service({ _, _ -> throw fatal })) }.isInstanceOf(fatal.javaClass)
        }
        assertThat(outcomes()).isEmpty()
        assertThat(queue.retried).isEmpty()
    }

    @Test
    fun `the retries span several days and end long before the amounts are erased`() {
        val window = (1 until ProductShadowService.DEFAULT_MAX_ATTEMPTS)
            .fold(Duration.ZERO) { sum, n -> sum + ProductShadowQueueRepositoryImpl.retryDelay(n) }

        assertThat(ProductShadowQueueRepositoryImpl.retryDelay(1)).isEqualTo(Duration.ofMinutes(10))
        assertThat(ProductShadowQueueRepositoryImpl.retryDelay(1_000)).isEqualTo(Duration.ofHours(12))
        assertThat(window).isBetween(Duration.ofDays(4), Duration.ofDays(7))
    }

    // --- claims --------------------------------------------------------------------------------------

    @Test
    fun `a run that lost its claim cannot overwrite or count what the next run finished`() {
        enqueue()
        catalog.during = {
            queue.expireLeases()
            service().runOnce(100)
        }
        run()

        assertThat(outcomes()).containsExactly("AGREED")
        assertThat(compared()).describedAs("counted by the run that wrote the row").isEqualTo(1.0)
        assertThat(count(ProductShadowService.LOST_LEASE)).isEqualTo(1.0)
    }

    @Test
    fun `a late retry does not reopen a finished input`() {
        enqueue()
        catalog.during = {
            queue.expireLeases()
            service().runOnce(100)
            throw IOException("the first run fails only now")
        }
        run()

        assertThat(outcomes()).containsExactly("AGREED")
        assertThat(queue.pending).isEmpty()
        assertThat(queue.retried).isEmpty()
        assertThat(count(ProductShadowRecorder.RETRIED)).isZero()
    }

    @Test
    fun `an input taken over before its turn is left to the run that holds it`() {
        enqueue()
        enqueue()
        // While the first is compared, both leases run out and another run claims both.
        catalog.during = {
            queue.expireLeases()
            queue.claim(100)
        }
        run()

        assertThat(catalog.calls).describedAs("the second is not even fetched").isEqualTo(1)
        assertThat(outcomes()).isEmpty()
        assertThat(compared()).isZero()
        assertThat(count(ProductShadowService.LOST_LEASE)).isEqualTo(2.0)
        assertThat(lastLost("lost_lease")).isPositive()
    }

    @Test
    fun `an input whose claims keep running out is closed`() {
        enqueue()
        repeat(3) {
            runBlocking { queue.claim(100) }
            queue.expireLeases()
        }
        run()

        assertThat(outcomes()).containsExactly("CLAIM_EXHAUSTED")
        assertThat(lastLost("claim_exhausted")).isPositive()
        assertThat(notComparable("processing_failed")).isEqualTo(1.0)
        assertThat(catalog.calls).isZero()
    }

    // --- writes --------------------------------------------------------------------------------------

    @Test
    fun `an outcome that could not be written is not counted, and the lease offers the input again`() {
        val id = enqueue()
        queue.writeFailure = IOException("connection lost")
        assertThat(run()).isEqualTo(1)

        assertThat(compared()).isZero()
        assertThat(count(ProductShadowService.PERSIST_FAILED)).isEqualTo(1.0)
        assertThat(lastLost("persist_failed")).isPositive()

        queue.writeFailure = null
        queue.expireLeases()
        assertThat(queue.pending.getValue(id).attempts).isEqualTo(1)
        run()
        assertThat(outcomes()).containsExactly("AGREED")
        assertThat(compared()).isEqualTo(1.0)
    }

    @Test
    fun `a failed lease renewal is an attempt`() {
        enqueue()
        queue.touchFailure = IOException("connection lost")
        run()

        assertThat(queue.retried).containsExactly("TRANSIENT_FAILURE")
        assertThat(count(ProductShadowService.TOUCH_FAILED)).isEqualTo(1.0)
        assertThat(lastLost("persist_failed") + lastLost("lost_lease")).describedAs("it is retried").isZero()
        assertThat(catalog.calls).isZero()
    }
}
