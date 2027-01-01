// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.transaction.application.port.out.AccountBookingPort
import com.openbank.transaction.application.port.out.DisputeRefundRepository
import com.openbank.transaction.application.port.out.TransactionEventPublisher
import com.openbank.transaction.application.port.out.TransactionRepository
import com.openbank.transaction.application.usecase.DisputeRefundService
import com.openbank.transaction.application.usecase.TransactionUpdateConflictException
import com.openbank.transaction.application.workflow.BranchPaymentDispatch
import com.openbank.transaction.application.workflow.PaymentActivitiesImpl
import com.openbank.transaction.domain.model.DisputeRefund
import com.openbank.transaction.domain.model.DisputeRefundRefusal
import com.openbank.transaction.domain.model.DisputeRefundRequest
import com.openbank.transaction.domain.model.DisputeRefundStatus
import com.openbank.transaction.domain.model.TransactionStatus
import com.openbank.transaction.domain.model.TransactionType
import com.openbank.transaction.domain.model.refundRequest
import com.openbank.transaction.it.PostgresRedpandaTestResource
import io.mockk.coEvery
import io.mockk.mockk
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Crashes and races of the refund, over real PostgreSQL. The schedule is parked, so each test runs
 * the steps itself and stops between any two of them.
 */
@QuarkusTest
@TestProfile(DisputeRefundRecoveryIT.ScheduleParked::class)
class DisputeRefundRecoveryIT {
    @Inject
    lateinit var fixture: DisputeRefundFixture

    @Inject
    lateinit var service: DisputeRefundService

    @Inject
    lateinit var refunds: DisputeRefundRepository

    @Inject
    lateinit var transactions: TransactionRepository

    @Inject
    lateinit var accounts: AccountBookingPort

    @Inject
    lateinit var events: TransactionEventPublisher

    @Inject
    lateinit var activities: PaymentActivitiesImpl

    @Inject
    lateinit var mapper: ObjectMapper

    @Test
    fun `a crash after the refund was committed and before its workflow started pays once`() {
        val payment = fixture.completedPayment()
        val request = refundRequest(payment)
        receive(request)

        fixture.onVertx { serviceThatDiesBeforeDispatch().bookReceived() }

        val booked = checkNotNull(fixture.refund(request.disputeId))
        assertThat(booked.status).isEqualTo("BOOKING")
        val refundId = checkNotNull(booked.refundTransactionId)
        assertThat(fixture.transaction(refundId).status).isEqualTo(TransactionStatus.PENDING)
        assertThat(fixture.ledgerPostings(refundId)).isZero()

        // The restarted process: booking again finds nothing to book, finishing starts the workflow.
        fixture.onVertx { service.bookReceived() }
        finishUntil(request, "POSTED")
        assertPaidOnce(payment.id, request, refundId)
    }

    @Test
    fun `a crash after the ledger posted and before the outcome was recorded reports it and does not post again`() {
        val payment = fixture.completedPayment()
        val request = refundRequest(payment)
        receive(request)
        fixture.onVertx { service.bookReceived() }
        val refundId = checkNotNull(fixture.refund(request.disputeId)?.refundTransactionId)
        await().atMost(WAIT).untilAsserted {
            assertThat(fixture.transaction(refundId).status).isEqualTo(TransactionStatus.COMPLETED)
        }
        assertThat(fixture.refund(request.disputeId)?.status).isEqualTo("BOOKING")
        assertThat(fixture.outcomes(request.disputeId)).isZero()

        // The event comes back too, because the crashed consumer never acknowledged it.
        receive(request)
        repeat(2) {
            fixture.onVertx {
                service.bookReceived()
                service.finishBooked()
            }
        }
        assertThat(fixture.refund(request.disputeId)?.status).isEqualTo("POSTED")
        assertPaidOnce(payment.id, request, refundId)
    }

    @Test
    fun `one run works through a whole batch, although every workflow start leaves the context`() {
        fun batch() = List(BATCH) { refundRequest(fixture.completedPayment()).also(::receive) }
        fun refundIds(requests: List<DisputeRefundRequest>) =
            requests.map { checkNotNull(fixture.refund(it.disputeId)?.refundTransactionId) }

        // Booked and started by one run each, without a second run that could hide a lost step.
        val booked = batch()
        fixture.onVertx { service.bookReceived() }
        val crashed = batch()
        fixture.onVertx { serviceThatDiesBeforeDispatch().bookReceived() }
        fixture.onVertx { service.finishBooked() }

        val all = booked + crashed
        await().atMost(WAIT).untilAsserted {
            assertThat(refundIds(all).map { fixture.transaction(it).status }).containsOnly(TransactionStatus.COMPLETED)
        }
        fixture.onVertx { service.finishBooked() }
        assertThat(all.map { fixture.refund(it.disputeId)?.status }).containsOnly("POSTED")
        all.zip(refundIds(all)).forEach { (request, id) -> assertPaidOnce(request.originalTransactionId, request, id) }
    }

    @Test
    fun `two disputes about one payment at the same time give one refund, also when both are partial`() {
        repeat(ROUNDS) {
            val payment = fixture.completedPayment()
            val half = refundRequest(payment).copy(fullRefund = false, amount = BigDecimal("350.00"))
            val other = half.copy(disputeId = UUID.randomUUID(), amount = BigDecimal("400.00"))

            val stored = together({ receive(half) }, { receive(other) }).map { it.getOrThrow() }

            assertThat(stored.map { it.status })
                .containsExactlyInAnyOrder(DisputeRefundStatus.RECEIVED, DisputeRefundStatus.REFUSED)
            assertThat(stored.mapNotNull { it.refusal }).containsExactly(DisputeRefundRefusal.ALREADY_REFUNDED)
        }
    }

    @Test
    fun `the same event handled twice at the same time is stored once`() {
        repeat(ROUNDS) {
            val request = refundRequest(fixture.completedPayment())
            val results = together({ receive(request) }, { receive(request) })
            assertThat(results.count { it.isSuccess }).isGreaterThanOrEqualTo(1)
            assertThat(receive(request).status).isEqualTo(DisputeRefundStatus.RECEIVED)
        }
    }

    @Test
    fun `a dispute cannot change what it asked for`() {
        val request = refundRequest(fixture.completedPayment())
        receive(request)
        assertThatThrownBy { receive(request.copy(fullRefund = false, amount = BigDecimal.ONE)) }
            .hasMessageContaining("different refund")
        assertThat(fixture.answers(request.disputeId)).isEmpty()
        // Nor under the next attempt, because this one may be paid at any moment. That one is answered.
        receive(request.copy(attempt = 2, fullRefund = false, amount = BigDecimal.ONE))
        assertThat(fixture.answers(request.disputeId)).containsExactly("2 REFUSED ALREADY_REFUNDED")
        assertThat(receive(request).request.amount).isEqualByComparingTo(request.amount)
        assertThat(fixture.refund(request.disputeId)?.status).isEqualTo("RECEIVED")
    }

    @Test
    fun `a later attempt after a hand-over goes to a person again and is never booked`() {
        val first = transfer(sameOwner = true)
        fixture.onVertx { service.handOverReceived() }
        val second = first.copy(attempt = 2, makerId = "third", checkerId = "fourth")

        val answered = listOf("1 MANUAL_DUE OWN_ACCOUNT_TRANSFER", "2 MANUAL_DUE OWN_ACCOUNT_TRANSFER")
        // The second attempt, its duplicate, and an old copy of the first one that arrives after it.
        listOf(second, second, first).forEach {
            assertThat(receive(it).request.attempt).isEqualTo(2)
            assertThat(fixture.answers(first.disputeId)).isEqualTo(answered)
        }
        fixture.onVertx { service.bookReceived() }
        assertThat(fixture.refund(first.disputeId))
            .isEqualTo(StoredRefund("MANUAL_DUE", "OWN_ACCOUNT_TRANSFER", null))
        assertThat(fixture.returnsOf(first.originalTransactionId)).isZero()

        fixture.onVertx { service.recordManualPayment(first.disputeId) }
        receive(second.copy(attempt = 3))
        assertThat(fixture.answers(first.disputeId)).isEqualTo(answered + "3 REFUSED ALREADY_REFUNDED")
        assertThat(fixture.refund(first.disputeId)?.status).isEqualTo("PAID_MANUALLY")
    }

    @Test
    fun `a later attempt with other facts is refused visibly and the payment stays claimed`() {
        val payment = fixture.completedPayment()
        val request = refundRequest(payment)
        receive(request)
        fixture.onVertx { service.handOverReceived() }

        receive(request.copy(attempt = 2, amount = BigDecimal("700.01")))
        receive(request.copy(attempt = 3, dueDate = request.dueDate.plusDays(1)))
        receive(request.copy(attempt = 3, originalTransactionId = fixture.completedPayment().id))
        receive(request.copy(attempt = 4))

        assertThat(fixture.answers(request.disputeId)).containsExactly(
            "1 MANUAL_DUE AUTOMATIC_REFUND_OFF",
            "2 REFUSED AMOUNT_MISMATCH",
            "3 REFUSED REQUEST_CHANGED",
            "3 REFUSED REQUEST_CHANGED",
            "4 MANUAL_DUE AUTOMATIC_REFUND_OFF",
        )
        assertThat(receive(refundRequest(payment)).refusal).isEqualTo(DisputeRefundRefusal.ALREADY_REFUNDED)
        assertThat(fixture.returnsOf(payment.id)).isZero()
    }

    @Test
    fun `a refused request is decided again when a corrected one arrives, and an old copy changes nothing`() {
        val payment = fixture.completedPayment()
        val corrected = refundRequest(payment).copy(attempt = 2)
        val wrong = corrected.copy(attempt = 1, amount = BigDecimal("700.01"))
        assertThat(receive(wrong).refusal).isEqualTo(DisputeRefundRefusal.AMOUNT_MISMATCH)

        assertThat(receive(corrected).status).isEqualTo(DisputeRefundStatus.RECEIVED)
        assertThat(receive(wrong).status).isEqualTo(DisputeRefundStatus.RECEIVED)

        fixture.onVertx { service.bookReceived() }
        finishUntil(corrected, "POSTED")
        val refundId = checkNotNull(fixture.refund(corrected.disputeId)?.refundTransactionId)
        assertThat(fixture.transaction(refundId).amount).isEqualTo(payment.baseAmount)
        assertThat(fixture.returnsOf(payment.id)).isEqualTo(1)
        // One for the refusal, one for the payment.
        assertThat(fixture.outcomes(corrected.disputeId)).isEqualTo(2)
    }

    @Test
    fun `a corrected request is still refused when another dispute claimed the payment meanwhile`() {
        val payment = fixture.completedPayment()
        val first = refundRequest(payment)
        receive(first.copy(amount = BigDecimal("700.01")))
        receive(refundRequest(payment))
        assertThat(receive(first.copy(attempt = 2)).refusal).isEqualTo(DisputeRefundRefusal.ALREADY_REFUNDED)
    }

    @Test
    fun `a posting the ledger refuses for good goes to a person, unless the ledger already holds it`() {
        listOf(null to "MANUAL_DUE", UUID.randomUUID() to "POSTED").forEach { (journal, end) ->
            val payment = fixture.completedPayment()
            val request = refundRequest(payment)
            receive(request)
            fixture.onVertx { serviceThatDiesBeforeDispatch().bookReceived() }
            fixture.ledgerRefuses(checkNotNull(fixture.refund(request.disputeId)?.refundTransactionId), journal)

            finishUntil(request, end)

            assertThat(fixture.refund(request.disputeId)?.reason)
                .isEqualTo(if (end == "MANUAL_DUE") "PAYMENT_FAILED" else null)
            // Either way the payment stays claimed.
            assertThat(receive(refundRequest(payment)).refusal).isEqualTo(DisputeRefundRefusal.ALREADY_REFUNDED)
        }
    }

    @Test
    fun `several final refusals in a row all reach a person, and an ordinary posting right after them succeeds`() {
        val refused = List(BATCH) { refundRequest(fixture.completedPayment()).also(::receive) }
        fixture.onVertx { serviceThatDiesBeforeDispatch().bookReceived() }
        refused.forEach {
            fixture.ledgerRefuses(checkNotNull(fixture.refund(it.disputeId)?.refundTransactionId), journal = null)
        }
        refused.forEach { finishUntil(it, "MANUAL_DUE") }

        val ordinary = fixture.completedPayment { it.copy(status = TransactionStatus.PENDING, completedAt = null) }
        assertThat(activities.postJournal(ordinary.id)).isNotNull()
        assertThat(fixture.ledgerPostings(ordinary.id)).isEqualTo(1)
    }

    @Test
    fun `a transfer between two accounts of one customer goes to a person, whatever the switch says`() {
        val steps = listOf<suspend () -> Unit>({ service.bookReceived() }, { service.handOverReceived() })
        steps.forEach { step ->
            val own = transfer(sameOwner = true)
            fixture.onVertx { step() }
            assertThat(fixture.refund(own.disputeId))
                .isEqualTo(StoredRefund("MANUAL_DUE", "OWN_ACCOUNT_TRANSFER", null))
        }
        val toSomebodyElse = transfer(sameOwner = false)
        fixture.onVertx { service.bookReceived() }
        assertThat(fixture.refund(toSomebodyElse.disputeId)?.status).isEqualTo("BOOKING")
    }

    private fun transfer(sameOwner: Boolean): DisputeRefundRequest {
        val target = UUID.randomUUID()
        val payment = fixture.completedPayment { it.copy(type = TransactionType.TRANSFER, targetAccountId = target) }
        if (sameOwner) {
            val owner = UUID.randomUUID()
            listOf(checkNotNull(payment.sourceAccountId), target).forEach { fixture.account(it, owner) }
        }
        return refundRequest(payment).also(::receive)
    }

    @Test
    fun `a refund and a reversal of the same payment exclude each other`() {
        val refunded = fixture.completedPayment()
        val readBefore = fixture.transaction(refunded.id)
        receive(refundRequest(refunded))
        // Read before the refund was accepted, and read after it: neither may be reversed any more.
        listOf(readBefore, fixture.transaction(refunded.id)).forEach { payment ->
            assertThatThrownBy { fixture.onVertx { transactions.update(payment.reverse()) } }
                .isInstanceOf(TransactionUpdateConflictException::class.java)
        }
        assertThat(fixture.transaction(refunded.id).status).isEqualTo(TransactionStatus.COMPLETED)

        val reversed = fixture.completedPayment()
        val reversal = fixture.transaction(reversed.id).reverse()
        fixture.onVertx { transactions.update(reversal) }
        assertThat(receive(refundRequest(reversed)).refusal).isEqualTo(DisputeRefundRefusal.ALREADY_REFUNDED)
    }

    @Test
    fun `while automatic refunds are off a person gets the refund and turning them on pays nothing twice`() {
        val payment = fixture.completedPayment()
        val request = refundRequest(payment)
        receive(request)

        fixture.onVertx { service.handOverReceived() }
        assertThat(fixture.refund(request.disputeId))
            .isEqualTo(StoredRefund("MANUAL_DUE", "AUTOMATIC_REFUND_OFF", null))
        fixture.onVertx {
            service.recordManualPayment(request.disputeId)
            service.bookReceived()
        }

        assertThat(fixture.refund(request.disputeId)?.status).isEqualTo("PAID_MANUALLY")
        assertThat(receive(refundRequest(payment)).refusal).isEqualTo(DisputeRefundRefusal.ALREADY_REFUNDED)
        assertThat(fixture.returnsOf(payment.id)).isZero()
        assertThat(fixture.outcomes(request.disputeId)).isEqualTo(1)
    }

    private fun assertPaidOnce(payment: UUID, request: DisputeRefundRequest, refundId: UUID) {
        assertThat(fixture.returnsOf(payment)).isEqualTo(1)
        assertThat(fixture.ledgerPostings(refundId)).isEqualTo(1)
        assertThat(fixture.outcomes(request.disputeId)).isEqualTo(1)
    }

    private fun finishUntil(request: DisputeRefundRequest, status: String) = await().atMost(WAIT).untilAsserted {
        fixture.onVertx { service.finishBooked() }
        assertThat(fixture.refund(request.disputeId)?.status).isEqualTo(status)
    }

    private fun receive(request: DisputeRefundRequest): DisputeRefund = fixture.onVertx { service.receive(request) }

    private fun serviceThatDiesBeforeDispatch(): DisputeRefundService {
        val dispatch = mockk<BranchPaymentDispatch>()
        coEvery { dispatch.start(any()) } throws IllegalStateException("Injected loss before the workflow start")
        return DisputeRefundService(refunds, transactions, accounts, events, dispatch, mapper, Clock.systemUTC())
    }

    private fun <T> together(vararg calls: () -> T): List<Result<T>> {
        val pool = Executors.newFixedThreadPool(calls.size)
        return try {
            pool.invokeAll(calls.map { call -> Callable { runCatching { call() } } }).map { it.get() }
        } finally {
            pool.shutdown()
        }
    }

    class ScheduleParked : QuarkusTestProfile {
        // The resources of other test classes would otherwise apply too.
        override fun disableGlobalTestResources(): Boolean = true

        override fun testResources(): List<QuarkusTestProfile.TestResourceEntry> = listOf(
            QuarkusTestProfile.TestResourceEntry(PostgresRedpandaTestResource::class.java),
            QuarkusTestProfile.TestResourceEntry(LedgerWireMockResource::class.java),
        )

        override fun getConfigOverrides() = mapOf(
            "openbank.transaction.dispute-refund.interval" to "PT12H",
            "openbank.outbox.dispatch-enabled" to "false",
        )
    }

    private companion object {
        const val ROUNDS = 5
        const val BATCH = 3

        // A final refusal is asked for twice, 30 s apart, before the refund ends without a journal.
        val WAIT: Duration = Duration.ofSeconds(75)
    }
}
