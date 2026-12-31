// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.infrastructure.rest

import com.openbank.dispute.domain.model.Dispute
import com.openbank.dispute.domain.model.DisputeRefund
import com.openbank.dispute.domain.model.DisputeResolution
import com.openbank.dispute.domain.model.DisputeStatus
import com.openbank.dispute.domain.model.DisputeType
import com.openbank.dispute.domain.model.RefundStatus
import com.openbank.dispute.domain.model.RemediationOutcome
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * A dispute as its customer may see it. customer-edge forwards these answers unchanged, so what is
 * not here does not reach the customer: who decided, approved or paid, and why a refund was refused.
 * Fields are listed one by one, so a new field of [Dispute] stays internal until somebody adds it.
 */
data class CustomerDispute(
    val id: UUID,
    val reference: String,
    val transactionId: UUID,
    val accountId: UUID,
    val partyId: UUID,
    val disputeType: DisputeType,
    val status: DisputeStatus,
    val resolution: DisputeResolution,
    val amount: BigDecimal,
    val currency: String,
    val description: String?,
    val merchantName: String?,
    val merchantId: String?,
    val transactionDate: LocalDate,
    val filingDate: LocalDate,
    val resolutionDeadline: LocalDate?,
    val resolvedAt: OffsetDateTime?,
    val chargebackAmount: BigDecimal?,
    val remediationOutcome: RemediationOutcome?,
    val remediationAmount: BigDecimal?,
    val refund: CustomerRefund?,
    val createdAt: OffsetDateTime,
    val updatedAt: OffsetDateTime,
) {
    companion object {
        fun of(d: Dispute) = CustomerDispute(
            id = d.id,
            reference = d.reference,
            transactionId = d.transactionId,
            accountId = d.accountId,
            partyId = d.partyId,
            disputeType = d.disputeType,
            status = d.status,
            resolution = d.resolution,
            amount = d.amount,
            currency = d.currency,
            description = d.description,
            merchantName = d.merchantName,
            merchantId = d.merchantId,
            transactionDate = d.transactionDate,
            filingDate = d.filingDate,
            resolutionDeadline = d.resolutionDeadline,
            resolvedAt = d.resolvedAt,
            chargebackAmount = d.chargebackAmount,
            remediationOutcome = d.remediationOutcome,
            remediationAmount = d.remediationAmount,
            refund = d.refund?.let(CustomerRefund::of),
            createdAt = d.createdAt,
            updatedAt = d.updatedAt,
        )
    }
}

enum class CustomerRefundStatus { IN_PROGRESS, PAID, NOT_DUE }

data class CustomerRefund(val status: CustomerRefundStatus, val dueDate: LocalDate) {
    companion object {
        fun of(refund: DisputeRefund) = CustomerRefund(
            status = when (refund.status) {
                RefundStatus.POSTED, RefundStatus.PAID_MANUALLY -> CustomerRefundStatus.PAID
                RefundStatus.NOT_DUE -> CustomerRefundStatus.NOT_DUE
                else -> CustomerRefundStatus.IN_PROGRESS
            },
            dueDate = refund.dueDate,
        )
    }
}
