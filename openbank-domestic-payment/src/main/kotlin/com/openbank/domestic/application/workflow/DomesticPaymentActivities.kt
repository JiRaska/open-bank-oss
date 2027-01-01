// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.libs.fincrime.ScreeningDecision
import io.temporal.activity.ActivityInterface
import java.util.UUID

@ActivityInterface
interface DomesticPaymentActivities {
    fun screenPayment(paymentId: UUID): ScreeningDecision
    fun validatePayment(paymentId: UUID)
    fun rejectPayment(paymentId: UUID)
    fun shadowFraudScore(paymentId: UUID)

    /**
     * #4403: score the payment and answer what the workflow must do with it. Supersedes
     * [shadowFraudScore] for runs started after the `fraud-enforcement` version marker; with
     * `openbank.domestic.fraud.enforcement-enabled` false it always answers PROCEED.
     */
    fun fraudGate(paymentId: UUID): FraudGateAction

    /**
     * Screens both names of a payment whose fraud hold was released, right before it goes to the scheme.
     * Every scheduled activity is a screening of its own; the attempts of one share it. A payment that is
     * no longer VALIDATED is not screened and answers CLEAR: [submitScheme] does not send it.
     * Null is no answer, which is neither permission to send nor a reason to reject.
     */
    fun screenReleasedPayment(paymentId: UUID): ScreeningDecision?

    /** #4403: REJECTED with FRAUD_SUSPECTED. Notifies nobody: telling the customer is tipping-off. */
    fun rejectForFraud(paymentId: UUID, cause: FraudRejectCause)

    /**
     * ADR-0104 D4: submit the validated payment to the scheme and advance to SENT_TO_CLEARING or REJECTED.
     * An in-house payment whose payee does not exist is REJECTED here and never submitted (#19345), and so is
     * a payment whose debtor account may not be debited (ADR-0374 D4). A payment already claimed for dispatch
     * is refused by neither.
     */
    fun submitScheme(paymentId: UUID): DomesticPaymentStatus

    /**
     * ADR-0108: book the funds in transaction-service after the scheme confirms ACSC.
     * Returns SETTLED on success; stays SENT_TO_CLEARING if the service is unavailable
     * (Temporal retries via the activity retry policy).
     */
    fun settlePayment(paymentId: UUID): DomesticPaymentStatus
}
