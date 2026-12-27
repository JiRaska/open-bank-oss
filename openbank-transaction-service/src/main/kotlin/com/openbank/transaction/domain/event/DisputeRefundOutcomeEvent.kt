// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.domain.event

import com.openbank.transaction.domain.model.DisputeRefundRefusal
import com.openbank.transaction.domain.model.DisputeRefundStatus
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** Tells dispute-service what happened to the refund it asked for. Keyed by the dispute. */
data class DisputeRefundOutcomeEvent(
    val disputeId: UUID,
    /** The attempt of the request this answers. */
    val refundAttempt: Int,
    /** POSTED, REFUSED or MANUAL_DUE. */
    val outcome: DisputeRefundStatus,
    val reason: DisputeRefundRefusal?,
    val originalTransactionId: UUID,
    val refundTransactionId: UUID?,
    val accountId: UUID,
    val amount: BigDecimal,
    val currencyCode: String,
    val occurredAt: Instant,
    val eventType: String = EVENT_TYPE,
    val sourceService: String = "transaction-service",
) {
    companion object {
        const val EVENT_TYPE = "openbank.transactions.dispute-refund.outcome"
    }
}
