// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.domain.model

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID

class DisputeRefundTest {
    private val due = LocalDate.of(2026, 12, 3)
    private val decided = DisputeRefund(
        status = RefundStatus.AWAITING_APPROVAL,
        dueDate = due,
        decidedBy = "maker",
        approvedBy = "checker",
        refundTransactionId = UUID.randomUUID(),
        reason = "AMOUNT_MISMATCH",
    )

    @Test
    fun `the deadline is the end of the next business day`() {
        // Thursday 2026-12-03 is followed by a Friday; Friday by a weekend.
        assertThat(DisputeRefund.reportedOn(LocalDate.of(2026, 12, 3)).dueDate).isEqualTo("2026-12-04")
        assertThat(DisputeRefund.reportedOn(LocalDate.of(2026, 12, 4)).dueDate).isEqualTo("2026-12-07")
        // 24 to 26 December are bank holidays and the 27th is a Sunday.
        assertThat(DisputeRefund.reportedOn(LocalDate.of(2026, 12, 23)).dueDate).isEqualTo("2026-12-28")
    }

    @Test
    fun `a refund is late only while the customer has no money and the day is over`() {
        RefundStatus.entries.forEach { status ->
            val refund = decided.copy(status = status)
            val waiting = status !in setOf(RefundStatus.POSTED, RefundStatus.PAID_MANUALLY, RefundStatus.NOT_DUE)
            assertThat(refund.isOverdue(due.plusDays(1))).`as`("$status").isEqualTo(waiting)
            assertThat(refund.isOverdue(due)).`as`("$status on the day").isFalse()
        }
    }

    @Test
    fun `reopening, escalating and deciding for the merchant void the earlier decision`() {
        listOf(DisputeStatus.UNDER_REVIEW, DisputeStatus.ESCALATED, DisputeStatus.RESOLVED_MERCHANT).forEach {
            val after = decided.onStatus(it)
            val expected = if (it == DisputeStatus.RESOLVED_MERCHANT) RefundStatus.NOT_DUE else RefundStatus.UNDECIDED
            assertThat(after).`as`("$it").isEqualTo(DisputeRefund(status = expected, dueDate = due))
        }
    }

    @Test
    fun `once the refund was requested the dispute cannot move, and only an undecided one is withdrawn`() {
        val moving = setOf(
            RefundStatus.REQUESTED,
            RefundStatus.POSTED,
            RefundStatus.MANUAL_DUE,
            RefundStatus.PAID_MANUALLY,
        )
        for (from in moving) {
            for (to in DisputeStatus.entries) refused(from, to)
        }
        RefundStatus.entries.filterNot { it == RefundStatus.UNDECIDED }.forEach { refused(it, DisputeStatus.WITHDRAWN) }
        // Accepting the claim needs an amount and a named decision.
        RefundStatus.entries.forEach { refused(it, DisputeStatus.RESOLVED_CUSTOMER) }
    }

    private fun refused(from: RefundStatus, to: DisputeStatus) {
        assertThatThrownBy { decided.copy(status = from).onStatus(to) }.`as`("$from to $to")
            .isInstanceOf(IllegalStateException::class.java)
    }
}
