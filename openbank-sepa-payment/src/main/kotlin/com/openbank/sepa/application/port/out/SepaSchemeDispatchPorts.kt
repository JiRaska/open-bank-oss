// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.port.out

import com.openbank.sepa.domain.model.SchemeVerdict
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaSchemeDispatch
import java.time.Instant
import java.util.UUID

/**
 * The durable record of handing a payment to the scheme (#19423). [claim], [release] and [recordVerdict]
 * each commit in their own transaction, so the record survives a failure of the work that follows.
 */
interface SepaSchemeDispatchPort {
    suspend fun find(paymentId: UUID): SepaSchemeDispatch?

    /**
     * Claims the right to submit, as one conditional UPDATE that the database arbitrates. True only for
     * the caller that won; any other caller must not submit. Refused for a payment that is no longer
     * VALIDATED, is already claimed, or was validated by a release without this marker.
     */
    suspend fun claim(paymentId: UUID, claimedAt: Instant): Boolean

    /**
     * Undoes the caller's own claim. Only for a submission the gateway proved never left: releasing
     * allows the payment to be submitted again.
     */
    suspend fun release(paymentId: UUID, claimedAt: Instant): Boolean

    /** Records the scheme's answer to the caller's own claim, before the lifecycle write that follows. */
    suspend fun recordVerdict(
        paymentId: UUID,
        claimedAt: Instant,
        verdict: SchemeVerdict,
        reasonCode: String?,
    ): Boolean

    /** Commits REJECTED on the scheme's answer, with the answer and the event, in one transaction. */
    suspend fun rejectByScheme(payment: SepaPayment, outbox: SepaPaymentOutboxMessage): SepaPayment
}

/**
 * The VALIDATED payments per dispatch state: claimed without a finished answer (held), validated by a
 * release without the marker (unknown), and provably not sent (unsent). For each the start of the oldest,
 * null when there is none, and the number. [overdueHeldCount] leaves out claims of a running attempt.
 */
data class SepaSchemeDispatchSnapshot(
    val oldestHeldAt: Instant?,
    val oldestUnknownAt: Instant?,
    val oldestUnsentAt: Instant?,
    val overdueHeldCount: Long,
    val unknownCount: Long,
    val unsentCount: Long,
)

interface SepaSchemeDispatchQuery {
    /** A claim made before [overdueBefore] counts as overdue. */
    suspend fun snapshot(overdueBefore: Instant): SepaSchemeDispatchSnapshot
}
