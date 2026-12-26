// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import com.openbank.domestic.application.port.out.AccountLookupPort
import com.openbank.domestic.application.port.out.AccountStandingLookup
import com.openbank.domestic.application.port.out.AccountStandingPort
import com.openbank.domestic.application.port.out.CustomerNotificationPort
import com.openbank.domestic.application.port.out.DomesticPaymentRepository
import com.openbank.domestic.application.port.out.PaymentEndMetricsPort
import com.openbank.domestic.application.port.out.customerSafeReason
import com.openbank.domestic.application.port.out.mayTellOwner
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.libs.vertx.runOnSafeVertxContext
import io.temporal.failure.ApplicationFailure
import jakarta.enterprise.context.ApplicationScoped
import org.jboss.logging.Logger
import java.util.UUID

@ApplicationScoped
open class PaymentFailedNoticeActivitiesImpl(
    private val payments: DomesticPaymentRepository,
    private val accounts: AccountLookupPort,
    private val standing: AccountStandingPort,
    private val notifications: CustomerNotificationPort,
    private val metrics: PaymentEndMetricsPort,
) : PaymentFailedNoticeActivities {

    private val log = Logger.getLogger(PaymentFailedNoticeActivitiesImpl::class.java)

    protected open fun <T> vtx(block: suspend () -> T): T = runOnSafeVertxContext(block)

    override fun sendPaymentFailedNotice(paymentId: UUID): Unit = vtx {
        val payment = payments.findById(paymentId)
        if (payment?.status != DomesticPaymentStatus.REJECTED) return@vtx
        if (mayTellOwner(payment.rejectReason)) {
            send(payment)
        } else {
            log.warnf("Payment %s was rejected without a customer notice; what to tell is a staff decision", paymentId)
        }
    }

    override fun recordNoticeGivenUp(paymentId: UUID) {
        metrics.recordNoticeGivenUp()
        log.errorf("The owner of rejected payment %s was not told: the notice was given up", paymentId)
    }

    private suspend fun send(payment: DomesticPayment) {
        val owner = accounts.findPartyByAccountId(payment.debtorAccountId)
        if (owner != null) {
            notifications.notifyPaymentFailed(
                paymentId = payment.id,
                partyId = owner,
                amount = payment.amount.amount,
                currency = payment.currency,
                reason = customerSafeReason(payment.rejectReason),
            )
        } else if (standing.debtorStanding(payment.debtorAccountId) == AccountStandingLookup.NoSuchAccount) {
            log.warnf("Payment %s was rejected; its debtor account does not exist, so nobody is told", payment.id)
        } else {
            throw ApplicationFailure.newFailure(
                "The account owner of rejected payment ${payment.id} is not resolved yet",
                "AccountOwnerUnresolved",
            )
        }
    }
}
