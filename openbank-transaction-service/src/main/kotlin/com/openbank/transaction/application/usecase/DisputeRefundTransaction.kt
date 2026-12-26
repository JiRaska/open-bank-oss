// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.usecase

import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.domain.money.Money
import com.openbank.transaction.domain.model.DisputeRefundRequest
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionStatus
import com.openbank.transaction.domain.model.TransactionType
import com.openbank.transaction.domain.settlement.SettlementDateResolver
import java.time.Instant

private const val REFUND_KEY_PREFIX = "dispute-refund:"

/** True for the credit that [refundTransaction] builds. */
internal fun Transaction.isDisputeRefund(): Boolean = isReversal && idempotencyKey.startsWith(REFUND_KEY_PREFIX)

/** The credit that returns [original] to the customer's account. */
internal fun refundTransaction(request: DisputeRefundRequest, original: Transaction, now: Instant): Transaction {
    val id = Ids.newId()
    val amount = Money.of(request.amount.setScale(original.baseAmount.amount.scale()), request.currencyCode)
    return Transaction(
        id = id,
        referenceNumber = "TXN${id.toString().replace("-", "")}",
        type = TransactionType.REVERSAL,
        // The bank pays: the payee of an internal transfer is not debited.
        sourceAccountId = null,
        targetAccountId = request.accountId,
        amount = amount,
        fxRate = null,
        baseAmount = amount,
        status = TransactionStatus.PENDING,
        description = "Refund of unauthorised payment ${original.referenceNumber}",
        // Art. 73(1): no later than the date the account was debited. The debit is on the booking
        // date; the value date of a converted or future-dated payment can be after it.
        valueDate = minOf(original.bookingDate, original.valueDate),
        bookingDate = now.atZone(SettlementDateResolver.BANK_ZONE).toLocalDate(),
        initiatedAt = now,
        completedAt = null,
        failedAt = null,
        failureReason = null,
        idempotencyKey = "$REFUND_KEY_PREFIX${request.disputeId}",
        version = 0L,
        reversalOf = original.id,
        isReversal = true,
        synthetic = original.synthetic,
        targetBookingContext = original.sourceBookingContext,
    )
}
