// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.workflow

import com.openbank.sepa.application.port.out.SepaPaymentOutboxMessage
import com.openbank.sepa.application.port.out.SepaPaymentRepository
import com.openbank.sepa.application.port.out.SepaSchemeDispatchPort
import com.openbank.sepa.domain.model.SchemeVerdict
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaSchemeDispatch
import java.time.Instant
import java.util.UUID

/** One payment's dispatch record for tests without a database. The real one is proven by the ITs. */
class InMemorySchemeDispatch(private val payments: SepaPaymentRepository) : SepaSchemeDispatchPort {
    var current = SepaSchemeDispatch(tracked = true)

    /** The next claims fail before anything is written, like a database that is briefly away. */
    var claimFailures = 0

    override suspend fun find(paymentId: UUID) = current

    override suspend fun claim(paymentId: UUID, claimedAt: Instant): Boolean {
        if (claimFailures > 0) {
            claimFailures--
            error("synthetic transient claim failure")
        }
        if (current.mayHaveBeenSent) return false
        current = current.copy(claimedAt = claimedAt)
        return true
    }

    override suspend fun release(paymentId: UUID, claimedAt: Instant): Boolean {
        if (current.claimedAt != claimedAt || current.verdict != null) return false
        current = current.copy(claimedAt = null)
        return true
    }

    override suspend fun recordVerdict(
        paymentId: UUID,
        claimedAt: Instant,
        verdict: SchemeVerdict,
        reasonCode: String?,
    ): Boolean {
        if (current.claimedAt != claimedAt || current.verdict != null) return false
        current = current.copy(verdict = verdict, reasonCode = reasonCode)
        return true
    }

    override suspend fun rejectByScheme(payment: SepaPayment, outbox: SepaPaymentOutboxMessage): SepaPayment =
        payments.update(payment, outbox)
}
