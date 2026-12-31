// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.application.usecase

import com.openbank.sepainstant.application.port.out.PaymentLimitAnswer
import com.openbank.sepainstant.application.port.out.PaymentLimitPort
import com.openbank.sepainstant.application.port.out.PaymentLimitSettlement
import com.openbank.sepainstant.application.port.out.SchemeGatewayPort
import com.openbank.sepainstant.application.port.out.SchemeGatewayUnavailableException
import com.openbank.sepainstant.application.port.out.SchemeSubmissionOutcome
import com.openbank.sepainstant.application.port.out.SctInstPaymentRepository
import com.openbank.sepainstant.application.port.out.SctInstSchemeClaimRepository
import com.openbank.sepainstant.domain.model.SctInstPayment
import com.openbank.sepainstant.domain.model.SctInstStatus
import io.smallrye.mutiny.Uni
import org.jboss.logging.Logger
import java.time.Clock
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit

/**
 * Persists an SCT Inst payment and claims it before the scheme call (#19436).
 * The unique idempotency key decides which caller may submit. A payment that may
 * already have been sent stays PENDING. The claim is cleared only when the gateway
 * proves the request never left, and only then may the same payment be retried
 * inside the instant time limit.
 */
class SctInstSchemeDispatch(
    private val repo: SctInstPaymentRepository,
    private val claims: SctInstSchemeClaimRepository,
    private val schemeGatewayPort: SchemeGatewayPort,
    private val clock: Clock,
    private val timeoutSeconds: Long,
    private val paymentLimits: PaymentLimitPort,
) {
    private val log = Logger.getLogger(SctInstSchemeDispatch::class.java)

    fun reserveAndSubmit(base: SctInstPayment): Uni<SchemeDispatchResult> {
        val claimedAt = claimTimestamp()
        val reserved = base.copy(
            schemeCleared = true,
            schemeDispatchedAt = claimedAt,
            status = SctInstStatus.PENDING,
        )
        return claims.reserveForScheme(reserved).flatMap { stored ->
            if (stored.paymentId != reserved.paymentId) {
                Uni.createFrom().item(SchemeDispatchResult.Existing(stored))
            } else {
                submitOwned(stored)
            }
        }
    }

    fun retryIfReleased(existing: SctInstPayment): Uni<SchemeDispatchResult>? {
        if (!existing.mayRetryScheme(clock, timeoutSeconds)) return null
        val claimedAt = claimTimestamp()
        return claims.claimSchemeDispatch(existing.paymentId, claimedAt).flatMap { won ->
            if (!won) {
                repo.findByPaymentId(existing.paymentId).map { found ->
                    SchemeDispatchResult.Existing(found ?: existing)
                }
            } else {
                submitOwned(existing.copy(schemeDispatchedAt = claimedAt, schemeCleared = true))
            }
        }
    }

    private fun submitOwned(payment: SctInstPayment): Uni<SchemeDispatchResult> =
        paymentLimits.reserve(payment).flatMap { answer ->
            when (answer) {
                PaymentLimitAnswer.BYPASSED -> sendToScheme(payment)
                PaymentLimitAnswer.REFUSED -> Uni.createFrom().item(SchemeDispatchResult.LimitRefused(payment))
                PaymentLimitAnswer.UNAVAILABLE -> holdUnsent(payment)
                PaymentLimitAnswer.RESERVED -> sendWithinDeadline(payment)
            }
        }

    // The limit call consumes part of the end-to-end instant budget. A late answer cannot authorize dispatch.
    private fun sendWithinDeadline(payment: SctInstPayment): Uni<SchemeDispatchResult> =
        if (!OffsetDateTime.now(clock).isBefore(payment.createdAt.plusSeconds(timeoutSeconds))) {
            Uni.createFrom().item(SchemeDispatchResult.Expired(payment))
        } else {
            sendToScheme(payment)
        }

    private fun holdUnsent(payment: SctInstPayment): Uni<SchemeDispatchResult> =
        claims.clearSchemeDispatch(payment.paymentId).flatMap {
            repo.findByPaymentId(payment.paymentId).map { found ->
                SchemeDispatchResult.LimitUnavailable(found ?: payment.copy(schemeDispatchedAt = null))
            }
        }

    private fun sendToScheme(payment: SctInstPayment): Uni<SchemeDispatchResult> = schemeGatewayPort.submit(payment)
        .map<SchemeDispatchResult> { outcome -> SchemeDispatchResult.Verdict(payment, outcome) }
        .onFailure(SchemeGatewayUnavailableException::class.java).recoverWithUni { failure ->
            val unavailable = failure as SchemeGatewayUnavailableException
            holdAfterFailure(payment, unavailable).map { held -> SchemeDispatchResult.Held(held) }
        }

    private fun holdAfterFailure(
        payment: SctInstPayment,
        failure: SchemeGatewayUnavailableException,
    ): Uni<SctInstPayment> {
        log.warnf(
            failure,
            "Scheme gateway unavailable for instant payment %s; holding (requestLeftThisProcess=%s)",
            payment.paymentId,
            failure.requestLeftThisProcess,
        )
        val released = if (failure.requestLeftThisProcess) {
            Uni.createFrom().voidItem()
        } else {
            claims.clearSchemeDispatch(payment.paymentId)
        }
        return released.flatMap {
            repo.findByPaymentId(payment.paymentId).map { found -> found ?: payment }
        }
    }

    private fun claimTimestamp(): OffsetDateTime = OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS)
}

sealed class SchemeDispatchResult {
    data class LimitRefused(val payment: SctInstPayment) : SchemeDispatchResult()
    data class LimitUnavailable(val payment: SctInstPayment) : SchemeDispatchResult()
    data class Expired(val payment: SctInstPayment) : SchemeDispatchResult()
    data class Existing(val payment: SctInstPayment) : SchemeDispatchResult()
    data class Verdict(val payment: SctInstPayment, val outcome: SchemeSubmissionOutcome) : SchemeDispatchResult()
    data class Held(val payment: SctInstPayment) : SchemeDispatchResult()
}

internal fun SctInstPayment.mayRetryScheme(clock: Clock, timeoutSeconds: Long): Boolean {
    if (status != SctInstStatus.PENDING || !schemeCleared || schemeDispatchedAt != null) return false
    val deadline = createdAt.plusSeconds(timeoutSeconds)
    return !OffsetDateTime.now(clock).isAfter(deadline)
}

/**
 * Only rows owned by the scheme path have both markers, except a payment rejected because the limit
 * answer came too late: that rejection gives the claim back, and its reservation must still be released.
 * PENDING can be a live
 * submission, a lost response or a pending verdict. None allows a release.
 * A recall follows acceptance, so it cannot undo the original limit use.
 */
internal fun SctInstPayment.recordedLimitSettlement(): PaymentLimitSettlement? {
    if (!schemeCleared) return null
    if (schemeDispatchedAt == null) {
        val expiredUnsent = status == SctInstStatus.REJECTED && rejectReason == "TIMEOUT"
        return if (expiredUnsent) PaymentLimitSettlement.RELEASE else null
    }
    return when (status) {
        SctInstStatus.PROCESSING, SctInstStatus.SETTLED, SctInstStatus.RECALLED -> PaymentLimitSettlement.CONFIRM
        SctInstStatus.REJECTED -> if (rejectReason == "PAYMENT_LIMIT") null else PaymentLimitSettlement.RELEASE
        SctInstStatus.PENDING, SctInstStatus.TIMEOUT -> null
    }
}
