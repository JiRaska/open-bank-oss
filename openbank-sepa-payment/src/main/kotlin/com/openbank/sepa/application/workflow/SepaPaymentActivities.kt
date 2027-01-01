// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.workflow

import com.openbank.libs.fincrime.ScreeningDecision
import com.openbank.sepa.domain.model.SepaPaymentStatus
import io.temporal.activity.ActivityInterface
import java.util.UUID

@ActivityInterface
interface SepaPaymentActivities {
    fun screenPayment(paymentId: UUID): ScreeningDecision
    fun validatePayment(paymentId: UUID)
    fun rejectPayment(paymentId: UUID)
    fun shadowFraudScore(paymentId: UUID)

    /**
     * ADR-0104 D3: submit a VALIDATED payment's real ISO 20022 `pacs.008` to the scheme gateway and
     * advance it on the `pacs.002` verdict — `ACSC` → PROCESSING, `RJCT` → REJECTED (mapped reason).
     * The debtor account must allow a debit first (ADR-0374): if it does not, the payment is REJECTED.
     * Without an answer the attempt fails and is repeated; the last one ends as REJECTED too.
     * A payment that may already have been sent is not checked.
     * Fails closed: an unreachable gateway leaves the payment VALIDATED (held, never silently released).
     * No-op (returns the current status) unless the pilot flag is on and the payment is VALIDATED.
     * Returns the resulting [SepaPaymentStatus] so the workflow can report the terminal-ish state.
     */
    fun submitToScheme(paymentId: UUID): SepaPaymentStatus
}
