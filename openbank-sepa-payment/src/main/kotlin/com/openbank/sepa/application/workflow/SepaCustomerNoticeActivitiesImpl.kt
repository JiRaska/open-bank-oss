// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.workflow

import com.openbank.libs.vertx.runOnSafeVertxContext
import com.openbank.sepa.application.port.out.AccountOwnerLookup
import com.openbank.sepa.application.port.out.AccountOwnerPort
import com.openbank.sepa.application.port.out.CustomerNotificationPort
import com.openbank.sepa.application.port.out.NoticeFailure
import com.openbank.sepa.application.port.out.RejectedNoticeMetricsPort
import com.openbank.sepa.application.port.out.SepaPaymentRepository
import com.openbank.sepa.application.port.out.customerSafeReason
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaRejectReason
import jakarta.enterprise.context.ApplicationScoped
import org.jboss.logging.Logger
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

@ApplicationScoped
open class SepaCustomerNoticeActivitiesImpl(
    private val paymentRepository: SepaPaymentRepository,
    private val accountOwners: AccountOwnerPort,
    private val notifications: CustomerNotificationPort,
    private val metrics: RejectedNoticeMetricsPort,
) : SepaCustomerNoticeActivities {

    private val log = Logger.getLogger(SepaCustomerNoticeActivitiesImpl::class.java)

    protected open fun <T> runOnVertxContext(block: suspend () -> T): T = runOnSafeVertxContext(block)

    override fun notifyPaymentRejected(paymentId: UUID): Unit = runOnVertxContext {
        val payment = paymentRepository.findById(paymentId)
            ?: error("Payment $paymentId not found during customer notice activity")
        if (payment.status != SepaPaymentStatus.REJECTED) return@runOnVertxContext
        if (payment.rejectReason in NEVER_ANNOUNCED) {
            log.warnf("Payment %s was rejected without a customer notice; what to tell is a staff decision", paymentId)
            return@runOnVertxContext
        }
        when (val owner = accountOwners.ownerOf(payment.debtorAccountId)) {
            is AccountOwnerLookup.Found -> publish(payment, owner.partyId)
            AccountOwnerLookup.NoSuchAccount ->
                log.warnf("Payment %s was rejected; its debtor account has no owner to tell", paymentId)
            AccountOwnerLookup.Unavailable -> {
                metrics.failed(NoticeFailure.OWNER_UNAVAILABLE)
                error("The owner of the debtor account of payment $paymentId could not be read")
            }
        }
    }

    /** Returns only once the broker took the request. A refusal is counted and fails the attempt. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun publish(payment: SepaPayment, owner: UUID) {
        try {
            notifications.notifyPaymentFailed(
                paymentId = payment.id,
                partyId = owner,
                amount = payment.amount.amount,
                currency = payment.currency,
                reason = customerSafeReason(payment.rejectReason),
            )
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            metrics.failed(NoticeFailure.NOT_PUBLISHED)
            throw ex
        }
    }

    private companion object {
        /**
         * Screening and AML decisions. Submission can find a payment that staff rejected for one of them while
         * it waited, and even a neutral notice could then tell the customer about the control.
         */
        val NEVER_ANNOUNCED = setOf(SepaRejectReason.SANCTIONS_HIT, SepaRejectReason.AML_HOLD)
    }
}
