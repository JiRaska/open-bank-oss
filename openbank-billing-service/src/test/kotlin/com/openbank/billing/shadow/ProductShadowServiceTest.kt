// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.shadow

import com.openbank.billing.application.port.out.CatalogRevisionIrPort
import com.openbank.billing.application.port.out.CatalogRevisionMismatchException
import com.openbank.billing.application.port.out.CatalogRevisionUnavailableException
import com.openbank.billing.application.port.out.ErasedFacts
import com.openbank.billing.application.port.out.ProductShadowQueuePort
import com.openbank.billing.application.port.out.QueuedShadowInput
import com.openbank.billing.application.port.out.RevisionIrCopyPort
import com.openbank.billing.application.port.out.StoredRevisionIr
import com.openbank.billing.application.usecase.FeeShadowComparator
import com.openbank.billing.application.usecase.ProductShadowService
import com.openbank.billing.application.usecase.VerifiedRevisionResolver
import com.openbank.billing.domain.ProductShadowInput
import com.openbank.billing.domain.ShadowLegacyFee
import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.ProductEvaluationException
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.productrevision.HmacIrSigner
import com.openbank.libs.productrevision.IrSignatureVerifierPort
import com.openbank.libs.productrevision.IrSigningException
import com.openbank.libs.productrevision.RevisionIdentity
import com.openbank.libs.productrevision.shadow.ProductShadowRecorder
import com.openbank.libs.security.FieldProtectionException
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.IOException
import java.math.BigDecimal
import java.time.Duration
import java.util.UUID

private const val LAST_LOST = "openbank_product_shadow_last_evidence_lost_timestamp_seconds"

class ProductShadowServiceTest {

    private val registry = SimpleMeterRegistry()
    private val signer = HmacIrSigner(ShadowFixtures.SECRET.toByteArray(), "product-ir-publish")
    private val hash = ProductIrParser.parse(ShadowFixtures.IR).revisionHash

    private class Queue(vararg inputs: ProductShadowInput) : ProductShadowQueuePort {
        val pending = inputs.map { QueuedShadowInput(UUID.randomUUID(), it, 0) }.toMutableList()
        val completed = mutableMapOf<UUID, String>()
        val compared = mutableSetOf<UUID>()
        val retried = mutableMapOf<UUID, String>()

        /** Claims at their current attempt count, to offer retried rows again. */
        private val claimed = mutableMapOf<UUID, QueuedShadowInput>()
        var retries = 0

        /** This many row writes fail before the queue works. */
        var failWrites = 0
        var failTouch = false

        /** Another claim takes every row over after this many calls on it; null = never. */
        var takenOverAfter: Int? = null
        private var calls = 0

        private fun held() = takenOverAfter.let { it == null || calls++ < it }
        private fun written(): Boolean {
            if (failWrites-- > 0) error("database down")
            return held()
        }
        fun offerRetriedAgain() {
            pending += retried.keys.map { id -> claimed.getValue(id).let { it.copy(attempts = it.attempts + 1) } }
            retried.clear()
        }
        override suspend fun touch(item: QueuedShadowInput): Boolean {
            check(!failTouch) { "database down" }
            return held()
        }
        override suspend fun claim(limit: Int) = pending.take(limit).also { batch ->
            pending.removeAll(batch)
            batch.forEach { claimed[it.id] = it }
        }
        override suspend fun complete(item: QueuedShadowInput, outcome: String, compared: Boolean): Boolean {
            if (!written()) return false
            completed[item.id] = outcome
            if (compared) this.compared += item.id
            return true
        }
        override suspend fun retryLater(item: QueuedShadowInput, outcome: String): Boolean {
            if (!written()) return false
            retries++
            retried[item.id] = outcome
            return true
        }
        var erased = ErasedFacts(0, 0)
        override suspend fun eraseExpiredFacts(maxAge: java.time.Duration, limit: Int) = erased
    }

    private class Copies : RevisionIrCopyPort {
        val rows = mutableMapOf<String, StoredRevisionIr>()
        override suspend fun find(revisionId: String) = rows[revisionId]

        /** This many writes fail before the store works. */
        var failStores = 0
        override suspend fun store(copy: StoredRevisionIr): StoredRevisionIr {
            if (failStores-- > 0) error("database down")
            return rows.getOrPut(copy.revisionId) { copy }
        }
    }

    private fun signed(revisionId: String, json: String = ShadowFixtures.IR) = StoredRevisionIr(
        revisionId,
        true,
        ProductIrParser.parse(json).revisionHash,
        json,
        signer.sign(ShadowFixtures.pin(revisionId, json)),
        ShadowFixtures.identity(revisionId, json),
    )

    private val turnoverIr = ShadowFixtures.IR.replace(
        "\"attribute\":\"BALANCE\"",
        "\"attribute\":\"MONTHLY_TURNOVER\"",
    )

    private fun service(
        queue: Queue,
        fetch: (String) -> StoredRevisionIr,
        verifier: IrSignatureVerifierPort? = signer,
        copies: Copies = Copies(),
        comparator: FeeShadowComparator = FeeShadowComparator(ProductInterpreter(FinanceProductArithmetic)),
    ) = ProductShadowService(
        queue,
        VerifiedRevisionResolver(
            copies,
            object : CatalogRevisionIrPort {
                override suspend fun fetch(revisionId: String) = fetch(revisionId)
            },
            verifier,
            registry,
        ),
        comparator,
        ProductShadowRecorder(registry, "billing"),
        registry,
        maxAttempts = 2,
    )

    /** The unsupported-fact series' value, failing if the series is absent (absent is not 0). */
    private fun unsupportedCount(): Double {
        val counter = registry.find(ProductShadowRecorder.NOT_COMPARABLE)
            .tags("reason", "ir_fact_unsupported")
            .counter()
        assertThat(counter).describedAs("ir_fact_unsupported series registered").isNotNull()
        return counter!!.count()
    }

    private fun count(name: String, vararg tags: String) = registry.find(name).tags(*tags).counter()?.count() ?: 0.0

    /** Unix time the evidence was last lost for [cause]; fails if the series is absent (absent is not 0). */
    private fun lastLost(cause: String): Double {
        val gauge = registry.find(LAST_LOST).tags("cause", cause).gauge()
        assertThat(gauge).describedAs("evidence lost series for %s", cause).isNotNull()
        return gauge!!.value()
    }

    @Test
    fun `every series the alert rules read is registered at zero before the first input`() {
        service(Queue(), { signed(it) })

        assertThat(registry.find(ProductShadowRecorder.INPUTS).counters().map { it.count() }).containsExactly(0.0)
        assertThat(registry.find(ProductShadowRecorder.NOT_COMPARABLE).counters().map { it.id.getTag("reason") })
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
            )
        assertThat(registry.find(ProductShadowRecorder.NOT_COMPARABLE).counters().sumOf { it.count() }).isZero()
        val losses = registry.find(LAST_LOST).gauges()
        assertThat(losses.map { it.id.getTag("cause") to it.value() }).containsExactlyInAnyOrder(
            "claim_exhausted" to 0.0,
            "facts_expired" to 0.0,
            "persist_failed" to 0.0,
            "lost_lease" to 0.0,
            "revision_unavailable_exhausted" to 0.0,
            "verifier_unavailable_exhausted" to 0.0,
            "transient_failure_exhausted" to 0.0,
            "verification_failed_exhausted" to 0.0,
        )
    }

    @Test
    fun `an erasure is a loss only when it closed an input without a verdict`(): Unit = runBlocking {
        val queue = Queue()
        val service = service(queue, { signed(it) })
        fun lost() = registry.get(LAST_LOST).tags("cause", "facts_expired").gauge().value()

        queue.erased = ErasedFacts(rows = 5, unfinished = 0)
        assertThat(service.eraseExpiredFacts(Duration.ofDays(30), 10)).isEqualTo(5)
        assertThat(lost()).isZero()

        queue.erased = ErasedFacts(rows = 5, unfinished = 1)
        assertThat(service.eraseExpiredFacts(Duration.ofDays(30), 10)).isEqualTo(5)
        assertThat(lost()).isPositive()
    }

    @Test
    fun `a verified revision is compared per rule, agreement and divergence counted apart`(): Unit = runBlocking {
        val agree = ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged()))
        val diverge = ShadowFixtures.input("5000.00", listOf(ShadowFixtures.charged()), agree.productRevisionId)
        val queue = Queue(agree, diverge)
        service(queue, { signed(it) }).runOnce(10)
        assertThat(queue.completed.values).containsExactlyInAnyOrder("AGREED", "DIVERGED")
        assertThat(queue.compared).containsExactlyInAnyOrderElementsOf(queue.completed.keys)
        val tags = arrayOf("consumer", "billing", "product", "CA-TEST", "rule_id", "fee.maintenance")
        assertThat(count(ProductShadowRecorder.COMPARED, *tags)).isEqualTo(2.0)
        assertThat(count(ProductShadowRecorder.DIVERGED, *tags)).isEqualTo(1.0)
    }

    @Test
    fun `the unsupported-fact reason is registered at zero before any input is processed`() {
        service(Queue(), { signed(it) })
        assertThat(unsupportedCount()).isEqualTo(0.0)
    }

    @Test
    fun `a supported-fact revision never counts as ir_fact_unsupported`(): Unit = runBlocking {
        val queue = Queue(ShadowFixtures.input("1500.00", listOf(ShadowFixtures.charged())))
        service(queue, { signed(it) }).runOnce(10)
        assertThat(unsupportedCount()).isEqualTo(0.0)
    }

    @Test
    fun `a revision reading a fact billing never supplies is ir_fact_unsupported, not input_unknown`(): Unit =
        runBlocking {
            val revisionId = UUID.randomUUID().toString()
            val input = ShadowFixtures.input("1500.00", listOf(ShadowFixtures.charged()), revisionId)
                .copy(expectedRevision = ShadowFixtures.identity(revisionId, turnoverIr))
            val queue = Queue(input)
            service(queue, { signed(it, turnoverIr) }).runOnce(10)
            assertThat(queue.completed.values).containsExactly("IR_FACT_UNSUPPORTED")
            assertThat(unsupportedCount()).isEqualTo(1.0)
            assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "input_unknown")).isEqualTo(0.0)
            assertThat(registry.find(ProductShadowRecorder.COMPARED).counters()).isEmpty()
        }

    @Test
    fun `a required unknown balance is explicitly not comparable and never counted as agreement`(): Unit = runBlocking {
        val queue = Queue(ShadowFixtures.input(null, listOf(ShadowFixtures.charged())))
        service(queue, { signed(it) }).runOnce(10)
        assertThat(queue.completed.values).containsExactly("INPUT_UNKNOWN")
        assertThat(queue.compared).isEmpty()
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "input_unknown")).isEqualTo(1.0)
        assertThat(registry.find(ProductShadowRecorder.COMPARED).counters()).isEmpty()
        assertThat(registry.find(ProductShadowRecorder.DIVERGED).counters()).isEmpty()
    }

    @Test
    fun `all unmapped fees keep the frozen facts without recording a comparison`(): Unit = runBlocking {
        val unmapped = ShadowLegacyFee("OTHER", BigDecimal("2.00"), waived = false)
        val queue = Queue(ShadowFixtures.input("500.00", listOf(unmapped)))
        service(queue, { signed(it) }).runOnce(10)
        assertThat(queue.completed.values).containsExactly("RULE_UNMAPPED")
        assertThat(queue.compared).isEmpty()
        assertThat(registry.find(ProductShadowRecorder.COMPARED).counters()).isEmpty()
    }

    @Test
    fun `a compared fee never erases facts still needed by an unmapped fee`(): Unit = runBlocking {
        val unmapped = ShadowLegacyFee("OTHER", BigDecimal("2.00"), waived = false)
        val agree = ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged(), unmapped))
        val diverge = agree.copy(balance = BigDecimal("5000.00"))
        val queue = Queue(agree, diverge)
        service(queue, { signed(it) }).runOnce(10)
        assertThat(queue.completed.values).containsExactlyInAnyOrder("RULE_UNMAPPED", "DIVERGED")
        assertThat(queue.compared).isEmpty()
        val tags = arrayOf("consumer", "billing", "product", "CA-TEST", "rule_id", "fee.maintenance")
        assertThat(count(ProductShadowRecorder.COMPARED, *tags)).isEqualTo(2.0)
        assertThat(count(ProductShadowRecorder.DIVERGED, *tags)).isEqualTo(1.0)
    }

    @Test
    fun `a revision without IR, or with verification off, compares nothing and says why`(): Unit = runBlocking {
        val noIr = Queue(ShadowFixtures.unmigrated(ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged()))))
        service(noIr, { StoredRevisionIr(it, false, null, null, null) }).runOnce(10)
        assertThat(noIr.completed.values).containsExactly("NO_IR")
        val off = Queue(ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())))
        service(off, { signed(it) }, verifier = null).runOnce(10)
        assertThat(off.completed.values).containsExactly("VERIFICATION_DISABLED")
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "no_ir")).isEqualTo(1.0)
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "verification_disabled")).isEqualTo(1.0)
        assertThat(registry.find(ProductShadowRecorder.COMPARED).counters()).isEmpty()
    }

    @Test
    fun `a forged or missing signature is a verification failure, never a comparison`(): Unit = runBlocking {
        val forger = HmacIrSigner("another-secret-entirely-not-shared".toByteArray(), "product-ir-publish")
        val forged = Queue(ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())))
        service(forged, {
            StoredRevisionIr(
                it,
                true,
                hash,
                ShadowFixtures.IR,
                forger.sign(ShadowFixtures.pin(it)),
                ShadowFixtures.identity(it),
            )
        }).runOnce(10)
        val unsigned = Queue(ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())))
        service(unsigned, {
            StoredRevisionIr(it, true, null, ShadowFixtures.IR, null, ShadowFixtures.identity(it))
        }).runOnce(10)
        assertThat(forged.completed.values + unsigned.completed.values)
            .containsExactly("VERIFICATION_FAILED", "VERIFICATION_FAILED")
        assertThat(registry.find(ProductShadowRecorder.COMPARED).counters()).isEmpty()
    }

    @Test
    fun `an unreachable catalog or verifier is retried, then given up on after the attempt cap`(): Unit = runBlocking {
        val down = Queue(ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())))
        service(down, {
            throw CatalogRevisionUnavailableException("catalog unreachable", RuntimeException("boom"))
        }).runOnce(10)
        assertThat(down.retried.values).containsExactly("REVISION_UNAVAILABLE")
        val exhausted = Queue()
        exhausted.pending +=
            QueuedShadowInput(UUID.randomUUID(), ShadowFixtures.input("1.00", emptyList()), attempts = 1)
        service(exhausted, {
            throw CatalogRevisionUnavailableException("still down", RuntimeException("boom"))
        }).runOnce(10)
        assertThat(exhausted.completed.values).containsExactly("REVISION_UNAVAILABLE_EXHAUSTED")
        val verifierDown = Queue(ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())))
        service(verifierDown, { signed(it) }, verifier = { _, _ -> throw IrSigningException("HTTP 503") }).runOnce(10)
        assertThat(verifierDown.retried.values).containsExactly("VERIFIER_UNAVAILABLE")
    }

    @Test
    fun `the catalog is read once per revision and the local copy serves every later input`(): Unit = runBlocking {
        var fetches = 0
        val revisionId = UUID.randomUUID().toString()
        val queue = Queue(
            ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged()), revisionId),
            ShadowFixtures.input("600.00", listOf(ShadowFixtures.charged()), revisionId),
        )
        service(queue, {
            fetches++
            signed(it)
        }).runOnce(10)
        assertThat(fetches).isEqualTo(1)
        assertThat(queue.completed.values).containsOnly("AGREED")
    }

    @Test
    fun `old null snapshot facts finish once as observable unknown without retry`(): Unit = runBlocking {
        val queue = Queue(ShadowFixtures.input("500", listOf(ShadowFixtures.charged())).copy(evaluatedAt = null))
        val worker = service(queue, { signed(it) })
        assertThat(worker.runOnce(10)).isEqualTo(1)
        assertThat(queue.completed.values).containsExactly("INPUT_UNKNOWN")
        assertThat(queue.retried).isEmpty()
        assertThat(worker.runOnce(10)).isZero()
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "input_unknown")).isEqualTo(1.0)
        assertThat(registry.find(ProductShadowRecorder.COMPARED).counters()).isEmpty()
    }

    @Test
    fun `an unexpected failure retries that item, an unmappable row is final, and the batch carries on`(): Unit =
        runBlocking {
            val poison = ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged()))
            val healthy = ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged()))
            val queue = Queue(poison, healthy)
            queue.pending += QueuedShadowInput(UUID.randomUUID(), null, attempts = 0)
            service(queue, { id ->
                if (id == poison.productRevisionId) throw NullPointerException("interpreter defect") else signed(id)
            }).runOnce(10)
            assertThat(queue.completed.values).containsExactlyInAnyOrder("IR_EVALUATION_FAILED", "AGREED")
            assertThat(queue.retried.values).containsExactly("TRANSIENT_FAILURE")
            assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "ir_evaluation_failed")).isEqualTo(1.0)
            // Only the compared item may have its frozen facts erased.
            assertThat(queue.compared).hasSize(1)
        }

    @Test
    fun `a not-comparable outcome never asks for the frozen facts to be erased`(): Unit = runBlocking {
        val noIr = Queue(ShadowFixtures.unmigrated(ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged()))))
        service(noIr, { StoredRevisionIr(it, false, null, null, null) }).runOnce(10)
        val off = Queue(ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())))
        service(off, { signed(it) }, verifier = null).runOnce(10)
        assertThat(noIr.completed).hasSize(1)
        assertThat(off.completed).hasSize(1)
        assertThat(noIr.compared + off.compared).isEmpty()
    }

    @Test
    fun `a catalog answer for another revision is a verification failure and is never stored`(): Unit = runBlocking {
        val copies = Copies()
        val queue = Queue(ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())))
        service(queue, {
            throw CatalogRevisionMismatchException("catalog answered revision other for $it")
        }, copies = copies)
            .runOnce(10)
        assertThat(queue.completed.values).containsExactly("VERIFICATION_FAILED")
        assertThat(queue.retried).isEmpty()
        assertThat(copies.rows).isEmpty()
    }

    @Test
    fun `an input with no fee on either side is NO_FEES with its own counter, never AGREED`(): Unit = runBlocking {
        val empty = """{"irVersion":1,"productCode":"CA-EMPTY","currency":"EUR","fees":[],"hooks":{}}"""
        val emptyHash = ProductIrParser.parse(empty).revisionHash
        val emptyInput = ShadowFixtures.input("500.00", emptyList())
        val queue =
            Queue(emptyInput.copy(expectedRevision = ShadowFixtures.identity(emptyInput.productRevisionId, empty)))
        service(queue, {
            StoredRevisionIr(
                it,
                true,
                emptyHash,
                empty,
                signer.sign(ShadowFixtures.pin(it, empty)),
                ShadowFixtures.identity(it, empty),
            )
        }).runOnce(10)
        assertThat(queue.completed.values).containsExactly(ProductShadowService.NO_FEES)
        assertThat(queue.compared).isEmpty()
        assertThat(count(ProductShadowService.NOTHING_TO_COMPARE)).isEqualTo(1.0)
        assertThat(registry.find(ProductShadowRecorder.COMPARED).counters()).isEmpty()
    }

    @Test
    fun `legacy inputs without a captured identity are unknown and never consult a later copy`(): Unit = runBlocking {
        val copies = Copies()
        val input = ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())).copy(expectedRevision = null)
        val queue = Queue(input)
        service(queue, { error("A later response must not invent the historical pin") }, copies = copies).runOnce(10)
        assertThat(queue.completed.values).containsExactly("INPUT_UNKNOWN")
        assertThat(copies.rows).isEmpty()
        assertThat(registry.find(ProductShadowRecorder.COMPARED).counters()).isEmpty()
    }

    @Test
    fun `later catalog identity substitution is refused before any immutable copy is stored`(): Unit = runBlocking {
        val input = ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged()))
        val expected = input.expectedRevision!!
        val substitutions = listOf(
            expected.copy(productCode = "OTHER"),
            expected.copy(revisionId = UUID.randomUUID().toString()),
            expected.copy(revisionNumber = expected.revisionNumber + 1),
            expected.copy(
                irVersion =
                expected.irVersion + 1,
            ),
            expected.copy(revisionHash = "f".repeat(64)),
        )
        for (actual in substitutions) {
            val copies = Copies()
            val queue = Queue(input)
            val otherPin = RevisionIdentity(
                actual.productCode,
                UUID.fromString(actual.revisionId),
                actual.revisionNumber,
                actual.irVersion,
                actual.revisionHash,
            )
            service(queue, {
                signed(it).copy(identity = actual, signature = signer.sign(otherPin))
            }, copies = copies).runOnce(10)
            assertThat(queue.completed.values).containsExactly("VERIFICATION_FAILED")
            assertThat(copies.rows).isEmpty()
        }
    }

    @Test
    fun `a matching identity with an invalid signature is never stored`(): Unit = runBlocking {
        val input = ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged()))
        val copies = Copies()
        val queue = Queue(input)
        service(queue, {
            signed(it).copy(signature = signed(it).signature!!.copy(signature = "Zm9yZ2Vk"))
        }, copies = copies).runOnce(10)
        assertThat(queue.completed.values).containsExactly("VERIFICATION_FAILED")
        assertThat(copies.rows).isEmpty()
    }

    @Test
    fun `a failed verifier login is VERIFIER_UNAVAILABLE and retried, never a verdict on the IR`(): Unit = runBlocking {
        val queue = Queue(ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())))
        val loginFails = IrSignatureVerifierPort { _, _ -> throw FieldProtectionException("login refused") }
        service(queue, { signed(it) }, verifier = loginFails).runOnce(10)
        assertThat(queue.retried.values).containsExactly("VERIFIER_UNAVAILABLE")
        assertThat(queue.completed).isEmpty()
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "verifier_unavailable")).isEqualTo(1.0)
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "ir_evaluation_failed")).isZero()
    }

    @Test
    fun `a failing copy store is retried, and the input is compared once the store works`(): Unit = runBlocking {
        val copies = Copies().apply { failStores = 1 }
        val queue = Queue(ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())))
        val worker = service(queue, { signed(it) }, copies = copies)
        worker.runOnce(10)
        assertThat(queue.retried.values).containsExactly("TRANSIENT_FAILURE")
        assertThat(queue.completed).isEmpty()
        queue.offerRetriedAgain()
        worker.runOnce(10)
        assertThat(queue.completed.values).containsExactly("AGREED")
        assertThat(registry.find(ProductShadowRecorder.NOT_COMPARABLE).counters().sumOf { it.count() }).isZero()
    }

    @Test
    fun `an evaluation the interpreter refuses is final on the first attempt`(): Unit = runBlocking {
        val refusing = mockk<FeeShadowComparator>()
        every { refusing.compare(any(), any()) } throws ProductEvaluationException("run limit")
        val queue = Queue(ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())))
        service(queue, { signed(it) }, comparator = refusing).runOnce(10)
        assertThat(queue.completed.values).containsExactly("IR_EVALUATION_FAILED")
        assertThat(queue.retried).isEmpty()
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "ir_evaluation_failed")).isEqualTo(1.0)
        assertThat(count(ProductShadowService.COMPLETED, "outcome", "IR_EVALUATION_FAILED")).isEqualTo(1.0)
    }

    @Test
    fun `retries of a failure that stays are bounded and end under their own outcome`(): Unit = runBlocking {
        val queue = Queue(ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())))
        val worker = service(queue, { throw IOException("connection reset") })
        worker.runOnce(10)
        repeat(ATTEMPTS_ENOUGH) {
            queue.offerRetriedAgain()
            worker.runOnce(10)
        }
        assertThat(queue.retries).isEqualTo(2 - 1)
        assertThat(queue.completed.values).containsExactly("TRANSIENT_FAILURE_EXHAUSTED")
        assertThat(count(ProductShadowService.COMPLETED, "outcome", "TRANSIENT_FAILURE_EXHAUSTED")).isEqualTo(1.0)
        assertThat(lastLost("transient_failure_exhausted")).isPositive()
        assertThat(lastLost("claim_exhausted")).isZero()
    }

    @Test
    fun `a queue write that fails emits nothing, is counted and does not stop the batch`(): Unit = runBlocking {
        val queue = Queue(
            ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())),
            ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())),
        )
        queue.failWrites = 1
        service(queue, { signed(it) }).runOnce(10)
        assertThat(queue.completed.values).containsExactly("AGREED")
        assertThat(count(ProductShadowRecorder.COMPARED)).isEqualTo(1.0)
        assertThat(count(ProductShadowService.PERSIST_FAILED, "consumer", "billing")).isEqualTo(1.0)
        assertThat(lastLost("persist_failed")).isPositive()
    }

    @Test
    fun `an item taken over by another claim is neither processed nor written nor measured`(): Unit = runBlocking {
        var fetches = 0
        // Taken over before processing: the renewal says so and the catalog is never asked.
        val early = Queue(ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())))
        early.takenOverAfter = 0
        service(early, { signed(it).also { fetches++ } }).runOnce(10)
        assertThat(fetches).describedAs("catalog reads of a row already taken over").isZero()
        // Taken over while it was processed: the write is refused and its comparison is not counted.
        val late = Queue(ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())))
        late.takenOverAfter = 1
        service(late, { signed(it) }).runOnce(10)
        assertThat(early.completed.keys + late.completed.keys + early.retried.keys + late.retried.keys).isEmpty()
        assertThat(count(ProductShadowRecorder.COMPARED)).isZero()
        assertThat(count(ProductShadowService.LOST_LEASE)).isEqualTo(2.0)
        assertThat(lastLost("lost_lease")).isPositive()
    }

    @Test
    fun `a row whose claims used up every attempt ends as CLAIM_EXHAUSTED unprocessed`(): Unit = runBlocking {
        val queue = Queue()
        queue.pending += QueuedShadowInput(UUID.randomUUID(), ShadowFixtures.input("1.00", emptyList()), attempts = 2)
        service(queue, { error("must not be processed") }).runOnce(10)
        assertThat(queue.completed.values).containsExactly("CLAIM_EXHAUSTED")
        assertThat(lastLost("claim_exhausted")).isPositive()
    }

    @Test
    fun `a failed lease renewal is retried without processing the item`(): Unit = runBlocking {
        val queue = Queue(ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())))
        queue.failTouch = true
        var fetches = 0
        service(queue, { signed(it).also { fetches++ } }).runOnce(10)
        assertThat(fetches).describedAs("catalog reads without a renewed lease").isZero()
        assertThat(queue.retried.values).containsExactly("TRANSIENT_FAILURE")
    }

    @Test
    fun `cancellation and JVM errors still propagate`(): Unit = runBlocking {
        for (fatal in listOf(CancellationException("shutdown"), NoClassDefFoundError("broken"))) {
            val queue = Queue(ShadowFixtures.input("500.00", listOf(ShadowFixtures.charged())))
            val failure = runCatching { service(queue, { throw fatal }).runOnce(10) }.exceptionOrNull()
            assertThat(failure).isInstanceOf(fatal.javaClass)
            assertThat(queue.completed.keys + queue.retried.keys).isEmpty()
        }
    }

    private companion object {
        /** More runs than the attempt cap allows, so an unbounded retry would show. */
        const val ATTEMPTS_ENOUGH = 20
    }
}
