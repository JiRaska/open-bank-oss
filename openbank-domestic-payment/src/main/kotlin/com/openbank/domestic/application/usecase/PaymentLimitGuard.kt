// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.usecase

import com.openbank.domestic.application.port.out.PaymentLimitAnswer
import com.openbank.domestic.application.port.out.PaymentLimitMetricsPort
import com.openbank.domestic.application.port.out.PaymentLimitPort
import com.openbank.domestic.application.port.out.PaymentLimitSettlement
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.domain.model.DomesticTransferScope
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger

/** Longer than one call may take (2 s to connect, 5 s to answer), so it only ends a call that hangs. */
private const val CALL_TIMEOUT_MS = 8_000L

/**
 * The debtor account's payment limits (ADR-0374 D5), kept by account-service. Works with the admission
 * chain on or off, behind its own switch. A transfer between one customer's own accounts is not limited;
 * the service derives that scope itself and never takes it from the request.
 */
@ApplicationScoped
class PaymentLimitGuard(
    private val port: PaymentLimitPort,
    private val metrics: PaymentLimitMetricsPort,
    @ConfigProperty(name = "openbank.domestic.payment-limits.enabled", defaultValue = "false")
    private val enabled: Boolean,
) {
    private val log = Logger.getLogger(PaymentLimitGuard::class.java)

    /** Null when the payment is not subject to limits. */
    suspend fun reserve(payment: DomesticPayment): PaymentLimitAnswer? {
        if (!appliesTo(payment)) return null
        val answer = withTimeoutOrNull(CALL_TIMEOUT_MS) { port.reserve(payment) } ?: PaymentLimitAnswer.UNAVAILABLE
        if (answer == PaymentLimitAnswer.UNAVAILABLE) {
            log.warnf("No usable payment limit answer for payment %s; it is not submitted", payment.id)
        }
        metrics.recordAnswer(answer)
        return answer
    }

    /**
     * A re-drive can finish an idempotent limit operation after a lost response. In particular,
     * cancellation can finish its release before our outstanding reservation call reaches account-service.
     * REJECTED after acceptance is also possible at booking. A dispatch marker requires reconciliation.
     */
    suspend fun reconcile(payment: DomesticPayment) {
        when (payment.status) {
            DomesticPaymentStatus.SENT_TO_CLEARING,
            DomesticPaymentStatus.SETTLED,
            DomesticPaymentStatus.RETURNED,
            -> confirm(payment)
            DomesticPaymentStatus.CANCELLED,
            DomesticPaymentStatus.REJECTED,
            -> if (payment.schemeDispatchedAt == null) release(payment)
            DomesticPaymentStatus.RECEIVED,
            DomesticPaymentStatus.HELD,
            DomesticPaymentStatus.VALIDATED,
            -> Unit
        }
    }

    /** The scheme accepted the payment, so its amount stays used. */
    suspend fun confirm(payment: DomesticPayment) = settle(payment, "confirmed") { port.confirm(payment) }

    /** Only for a payment that was definitely not sent, or that the scheme refused. */
    suspend fun release(payment: DomesticPayment) = settle(payment, "released") { port.release(payment) }

    /**
     * Never fails the payment: its outcome is already recorded. A reservation that stays open keeps the
     * amount used for that day, which can refuse a later payment but never lets one over the limit.
     */
    private suspend fun settle(payment: DomesticPayment, end: String, call: suspend () -> PaymentLimitSettlement) {
        if (!appliesTo(payment)) return
        val result = withTimeoutOrNull(CALL_TIMEOUT_MS) { call() } ?: PaymentLimitSettlement.FAILED
        if (result == PaymentLimitSettlement.FAILED) {
            log.warnf("The limit reservation of payment %s could not be %s; it stays open", payment.id, end)
            metrics.recordSettlementFailed()
        }
    }

    private fun appliesTo(payment: DomesticPayment) =
        enabled && payment.transferScope != DomesticTransferScope.OWN_ACCOUNTS
}
