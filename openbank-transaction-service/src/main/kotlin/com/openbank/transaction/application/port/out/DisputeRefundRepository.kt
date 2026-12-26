// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.port.out

import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.transaction.domain.model.DisputeRefund
import com.openbank.transaction.domain.model.DisputeRefundRefusal
import com.openbank.transaction.domain.model.DisputeRefundRequest
import com.openbank.transaction.domain.model.DisputeRefundStatus
import com.openbank.transaction.domain.model.Transaction
import java.util.UUID

/** Durable state of unauthorised-payment refunds. Every write is one database transaction. */
interface DisputeRefundRepository {

    /**
     * Stores [request] once. Under a lock on the original payment it runs [decide] and stores the
     * row as RECEIVED, or as REFUSED together with [answer]'s event. Returns the stored row, which
     * for a redelivery is the one written the first time. An earlier attempt changes nothing. A later
     * attempt of a REFUSED request is decided again on the same row. In any other state a later attempt
     * is only answered: MANUAL_DUE again while a person owes the payment, otherwise REFUSED.
     */
    suspend fun receive(
        request: DisputeRefundRequest,
        decide: (original: Transaction?, alreadyRefunded: Boolean) -> DisputeRefundRefusal?,
        answer: (DisputeRefund) -> OutboxMessage,
    ): DisputeRefund

    suspend fun findOpen(status: DisputeRefundStatus, limit: Int): List<DisputeRefund>

    /** RECEIVED to BOOKING, with [refund] and its event. False when the row had already moved on. */
    suspend fun book(disputeId: UUID, refund: Transaction, event: OutboxMessage): Boolean

    /**
     * To MANUAL_DUE with its event, from RECEIVED (nothing was booked) or BOOKING (the workflow
     * ended without posting). False when the row is no longer in [from].
     */
    suspend fun handOver(
        disputeId: UUID,
        from: DisputeRefundStatus,
        reason: DisputeRefundRefusal,
        event: OutboxMessage,
    ): Boolean

    /** BOOKING to POSTED with its event. False when the row had already moved on. */
    suspend fun post(disputeId: UUID, event: OutboxMessage): Boolean

    /** MANUAL_DUE to PAID_MANUALLY. False when the row is in any other state or unknown. */
    suspend fun recordManualPayment(disputeId: UUID): Boolean
}
