// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.workflow

import com.openbank.libs.domain.money.Money
import com.openbank.sepa.application.port.out.AccountOwnerLookup
import com.openbank.sepa.application.port.out.CustomerNotificationPort
import com.openbank.sepa.application.port.out.NoticeFailure
import com.openbank.sepa.application.port.out.SepaPaymentRepository
import com.openbank.sepa.application.port.out.customerSafeReason
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaPaymentType
import com.openbank.sepa.domain.model.SepaRejectReason
import com.openbank.sepa.infrastructure.observability.RejectedNoticeMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class SepaCustomerNoticeActivitiesImplTest {
    private val owner = UUID.randomUUID()
    private var lookup: AccountOwnerLookup = AccountOwnerLookup.Found(owner)
    private val failures = mutableListOf<NoticeFailure>()
    private val repository = mockk<SepaPaymentRepository>()
    private val notifications = mockk<CustomerNotificationPort> {
        coJustRun { notifyPaymentFailed(any(), any(), any(), any(), any()) }
    }
    private val accountOwners = object : com.openbank.sepa.application.port.out.AccountOwnerPort {
        override suspend fun ownerOf(accountId: UUID) = lookup
    }
    private val notices = object : SepaCustomerNoticeActivitiesImpl(
        repository,
        accountOwners,
        notifications,
        { failures += it },
    ) {
        override fun <T> runOnVertxContext(block: suspend () -> T): T = runBlocking { block() }
    }

    private fun stored(status: SepaPaymentStatus, reason: SepaRejectReason?): SepaPayment = SepaPayment(
        id = UUID.randomUUID(), idempotencyKey = "notice", type = SepaPaymentType.SCT, status = status,
        debtorAccountId = UUID.randomUUID(), debtorIban = "DE89370400440532013000", debtorName = "Synthetic payer",
        creditorIban = "FR1420041010050500013M02606", creditorName = "Synthetic payee", creditorBic = "BNPAFRPPXXX",
        amount = Money.of("42.50", "EUR"), remittanceInfo = null, endToEndId = "notice", rejectReason = reason,
        rejectDetail = null, submittedAt = null, completedAt = null, createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
    ).also { coEvery { repository.findById(it.id) } returns it }

    private fun assertNobodyTold() =
        coVerify(exactly = 0) { notifications.notifyPaymentFailed(any(), any(), any(), any(), any()) }

    @Test
    fun `the owner is told, and a refusal reads neutrally`() {
        val payment = stored(SepaPaymentStatus.REJECTED, SepaRejectReason.DEBTOR_ACCOUNT_BLOCKED)

        notices.notifyPaymentRejected(payment.id)

        coVerify(exactly = 1) {
            notifications.notifyPaymentFailed(
                payment.id,
                owner,
                BigDecimal("42.50"),
                "EUR",
                "we could not complete it",
            )
        }
    }

    @Test
    fun `an owner that cannot be read fails the attempt so that Temporal repeats it`() {
        val payment = stored(SepaPaymentStatus.REJECTED, SepaRejectReason.TECHNICAL_ERROR)
        lookup = AccountOwnerLookup.Unavailable
        assertThatThrownBy { notices.notifyPaymentRejected(payment.id) }.isInstanceOf(IllegalStateException::class.java)
        assertNobodyTold()
        assertThat(failures).containsExactly(NoticeFailure.OWNER_UNAVAILABLE)

        lookup = AccountOwnerLookup.Found(owner)
        notices.notifyPaymentRejected(payment.id)
        coVerify(exactly = 1) {
            notifications.notifyPaymentFailed(payment.id, owner, any(), any(), "of a technical problem")
        }
    }

    @Test
    fun `a request the broker refuses is counted and fails the attempt so that Temporal repeats it`() {
        val payment = stored(SepaPaymentStatus.REJECTED, SepaRejectReason.TECHNICAL_ERROR)
        coEvery { notifications.notifyPaymentFailed(any(), any(), any(), any(), any()) } throws
            IllegalStateException("refused")

        assertThatThrownBy { notices.notifyPaymentRejected(payment.id) }.hasMessageContaining("refused")
        assertThat(failures).containsExactly(NoticeFailure.NOT_PUBLISHED)
    }

    @Test
    fun `every failure step is a series from the start and carries only the rail and the step`() {
        val registry = SimpleMeterRegistry()
        val metrics = RejectedNoticeMetrics().also { it.bindTo(registry) }

        metrics.failed(NoticeFailure.NOT_PUBLISHED)

        val counters = registry.find(RejectedNoticeMetrics.METRIC).counters()
        assertThat(counters.associate { it.id.getTag("step") to it.count() })
            .isEqualTo(mapOf("not_scheduled" to 0.0, "owner_unavailable" to 0.0, "not_published" to 1.0))
        assertThat(counters.flatMap { c -> c.id.tags.map { it.key } }.toSet())
            .containsExactlyInAnyOrder("rail", "step")
    }

    @Test
    fun `an account that does not exist has nobody to tell, and only a rejected payment is announced`() {
        lookup = AccountOwnerLookup.NoSuchAccount
        notices.notifyPaymentRejected(
            stored(SepaPaymentStatus.REJECTED, SepaRejectReason.DEBTOR_ACCOUNT_BLOCKED).id,
        )
        lookup = AccountOwnerLookup.Found(owner)
        notices.notifyPaymentRejected(stored(SepaPaymentStatus.VALIDATED, null).id)

        assertNobodyTold()
    }

    @Test
    fun `a screening or AML rejection is never announced, although its owner is known`() {
        for (reason in listOf(SepaRejectReason.SANCTIONS_HIT, SepaRejectReason.AML_HOLD)) {
            notices.notifyPaymentRejected(stored(SepaPaymentStatus.REJECTED, reason).id)
        }

        assertNobodyTold()
    }

    @Test
    fun `a reason is withheld exactly when its notice reads neutrally`() {
        val neutral = SepaRejectReason.entries.filter { customerSafeReason(it) == "we could not complete it" }

        assertThat(neutral).containsExactlyInAnyOrderElementsOf(
            SepaRejectReason.entries.filter { it.withheldFromCustomer },
        )
        assertThat(customerSafeReason(null)).isEqualTo("we could not complete it")
    }

    /** The reasons of this rail that customer-edge lists as readable. Extend both together. */
    @Test
    fun `only the listed reasons are readable for the customer`() {
        assertThat(SepaRejectReason.entries.filterNot { it.withheldFromCustomer }).containsExactlyInAnyOrder(
            SepaRejectReason.INSUFFICIENT_FUNDS,
            SepaRejectReason.INVALID_IBAN,
            SepaRejectReason.INVALID_BIC,
            SepaRejectReason.BENEFICIARY_ACCOUNT_CLOSED,
            SepaRejectReason.AMOUNT_LIMIT_EXCEEDED,
            SepaRejectReason.TECHNICAL_ERROR,
        )
    }
}
