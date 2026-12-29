// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.domain.model

import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.product.ir.RepaymentComponent
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** One committed split line with the ledger reference it is posted under. Never recomputed. */
data class RepaymentLine(val allocated: AllocatedComponent, val postingReference: String)

/**
 * One repayment: the intent committed before any money moves, and afterwards its receipt.
 *
 * The amount, the split, the dates and every reference are fixed when the row is written. A retry
 * replays them, so a reference can never carry a second amount. Only the outcome is written later.
 */
data class LoanRepayment(
    val id: UUID,
    val loanId: LoanId,
    val source: RepaymentSource,
    val idempotencyKey: String,
    /** The installment an [RepaymentSource.INSTALLMENT] repayment was asked for. */
    val targetInstallmentId: UUID? = null,
    val amount: Money,
    val allocationOrder: List<RepaymentComponent>,
    val lines: List<RepaymentLine>,
    val debitReference: String,
    /** The bank accounting day of the request: it decided what was due, and is the value date. */
    val businessDate: LocalDate,
    val requestedBy: String,
    val requestedAt: OffsetDateTime,
    val status: RepaymentStatus = RepaymentStatus.PENDING,
    /** Bound once, before the debit, so a retry cannot debit another account. */
    val debitAccountId: UUID? = null,
    /** Set when the debit is known to have happened; from then on the repayment can only be completed. */
    val debitConfirmedAt: OffsetDateTime? = null,
    /** The request's synthetic taint, so that a recovery carries it on. */
    val synthetic: Boolean = false,
    val finishedAt: OffsetDateTime? = null,
    val refusalCode: String? = null,
    val refusalReason: String? = null,
)
