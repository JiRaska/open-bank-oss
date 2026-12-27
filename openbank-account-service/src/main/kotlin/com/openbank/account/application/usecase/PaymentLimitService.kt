// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.`in`.PaymentLimitReservationKey
import com.openbank.account.application.port.`in`.PaymentLimitUseCase
import com.openbank.account.application.port.`in`.ReservePaymentLimitCommand
import com.openbank.account.application.port.`in`.ReservedPaymentLimit
import com.openbank.account.application.port.out.PaymentLimitDefaults
import com.openbank.account.application.port.out.PaymentLimitMetrics
import com.openbank.account.application.port.out.PaymentLimitReservationRepository
import com.openbank.account.application.port.out.PaymentLimitReserveOutcome
import com.openbank.account.application.port.out.PaymentLimitResult
import com.openbank.account.domain.model.PaymentLimitPolicy
import com.openbank.account.domain.model.PaymentLimitRefusal
import com.openbank.account.domain.model.PaymentLimitReservation
import com.openbank.account.domain.model.PaymentLimitReservationState
import com.openbank.libs.domain.error.DomainException
import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode
import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.libs.domain.error.ResourceNotFoundException
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.temporal.ChronoUnit

enum class PaymentLimitErrorCode(override val category: ErrorCategory, override val title: String) : ErrorCode {
    PAYMENT_LIMIT_PER_PAYMENT(ErrorCategory.RULE_VIOLATION, "The payment is over the per-payment limit"),
    PAYMENT_LIMIT_PER_DAY(ErrorCategory.RULE_VIOLATION, "The payment is over the daily limit"),
    PAYMENT_LIMIT_CURRENCY(ErrorCategory.RULE_VIOLATION, "The payment is not in the account's currency"),
    PAYMENT_LIMIT_NOT_CONFIGURED(ErrorCategory.UNAVAILABLE, "No payment limits are set for this currency"),
    ;

    override val code: String get() = name
}

private fun PaymentLimitRefusal.wireError(): PaymentLimitErrorCode = when (this) {
    PaymentLimitRefusal.PER_PAYMENT -> PaymentLimitErrorCode.PAYMENT_LIMIT_PER_PAYMENT
    PaymentLimitRefusal.PER_DAY -> PaymentLimitErrorCode.PAYMENT_LIMIT_PER_DAY
    PaymentLimitRefusal.CURRENCY_MISMATCH -> PaymentLimitErrorCode.PAYMENT_LIMIT_CURRENCY
    PaymentLimitRefusal.NOT_CONFIGURED -> PaymentLimitErrorCode.PAYMENT_LIMIT_NOT_CONFIGURED
}

class PaymentLimitRefusedException(reason: PaymentLimitErrorCode) :
    DomainException(reason.category, reason, reason.title)

class PaymentLimitReservationNotFoundException :
    ResourceNotFoundException("No limit reservation for this payment", "PAYMENT_LIMIT_RESERVATION_NOT_FOUND")

/** One counter per account for every rail, because a rail sees only its own payments (ADR-0374 D5). */
@ApplicationScoped
class PaymentLimitService(
    private val reservations: PaymentLimitReservationRepository,
    private val defaults: PaymentLimitDefaults,
    private val metrics: PaymentLimitMetrics,
    private val clock: Clock,
) : PaymentLimitUseCase {

    override suspend fun reserve(command: ReservePaymentLimitCommand): ReservedPaymentLimit {
        // PostgreSQL keeps microseconds; the answer to a replay must equal the first answer.
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val candidate = PaymentLimitReservation(
            paymentId = command.paymentId,
            accountId = command.accountId,
            amount = command.amount,
            reservedBy = command.rail,
            reservedAt = now,
        )
        val outcome = reservations.reserve(candidate, PaymentLimitPolicy.dayStart(now)) { currency, usedToday ->
            PaymentLimitPolicy.refusal(currency, command.amount, defaults.forCurrency(currency), usedToday)
        }
        return when (outcome) {
            is PaymentLimitReserveOutcome.Created -> {
                metrics.record(PaymentLimitResult.RESERVED)
                ReservedPaymentLimit(outcome.reservation, replayed = false)
            }
            is PaymentLimitReserveOutcome.Existing -> replay(candidate, outcome.reservation)
            is PaymentLimitReserveOutcome.Refused -> {
                metrics.record(outcome.refusal.asResult())
                throw PaymentLimitRefusedException(outcome.refusal.wireError())
            }
            PaymentLimitReserveOutcome.AccountNotFound ->
                throw AccountNotFoundException("Account not found: ${command.accountId}")
        }
    }

    private fun replay(candidate: PaymentLimitReservation, stored: PaymentLimitReservation): ReservedPaymentLimit {
        if (!stored.isSamePayment(candidate)) {
            conflict("PAYMENT_LIMIT_KEY_REUSED", "The payment id already belongs to a different reservation")
        }
        // A released amount is free for other payments, so this payment may not go out on it.
        if (stored.state == PaymentLimitReservationState.RELEASED) {
            conflict("PAYMENT_LIMIT_RESERVATION_RELEASED", "The reservation for this payment was already released")
        }
        metrics.record(PaymentLimitResult.REPLAYED)
        return ReservedPaymentLimit(stored, replayed = true)
    }

    override suspend fun confirm(key: PaymentLimitReservationKey): PaymentLimitReservation =
        settle(key, PaymentLimitReservationState.CONFIRMED, PaymentLimitResult.CONFIRMED)

    override suspend fun release(key: PaymentLimitReservationKey): PaymentLimitReservation =
        settle(key, PaymentLimitReservationState.RELEASED, PaymentLimitResult.RELEASED)

    /** Repeating the same settlement is harmless; asking for the other one is a conflict. */
    private suspend fun settle(
        key: PaymentLimitReservationKey,
        target: PaymentLimitReservationState,
        result: PaymentLimitResult,
    ): PaymentLimitReservation {
        val settledAt = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val changed = reservations.settle(key, target, settledAt)
        val stored = reservations.find(key) ?: throw PaymentLimitReservationNotFoundException()
        if (stored.state != target) {
            conflict("PAYMENT_LIMIT_RESERVATION_SETTLED", "The reservation is already ${stored.state}")
        }
        if (changed) metrics.record(result)
        return stored
    }

    private fun conflict(code: String, message: String): Nothing {
        metrics.record(PaymentLimitResult.CONFLICT)
        throw ResourceConflictException(message, code)
    }

    private fun PaymentLimitRefusal.asResult(): PaymentLimitResult = when (this) {
        PaymentLimitRefusal.PER_PAYMENT -> PaymentLimitResult.REFUSED_PER_PAYMENT
        PaymentLimitRefusal.PER_DAY -> PaymentLimitResult.REFUSED_PER_DAY
        PaymentLimitRefusal.CURRENCY_MISMATCH -> PaymentLimitResult.REFUSED_CURRENCY_MISMATCH
        PaymentLimitRefusal.NOT_CONFIGURED -> PaymentLimitResult.REFUSED_NOT_CONFIGURED
    }
}
