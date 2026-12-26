// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.port.out

import com.openbank.domestic.domain.model.DomesticPayment
import java.util.UUID

/**
 * Out-port for booking the funds via transaction-service after the scheme confirms ACSC
 * (ADR-0108). A successful outcome carries the [transactionId] that was booked; the adapter
 * is idempotent — a duplicate call with the same [DomesticPayment.id] returns the same
 * outcome without double-booking.
 */
interface SettlementPort {
    suspend fun settle(payment: DomesticPayment): SettlementOutcome
}

/**
 * The result of a settlement attempt. [settled] is true on a first book and on a replay of the same
 * idempotency key — transaction-service returns the existing transaction as 201 rather than 409.
 */
data class SettlementOutcome(val settled: Boolean, val transactionId: UUID?)

/**
 * Thrown when transaction-service is reachable but returns an unrecoverable error (5xx, parse
 * failure, etc.), or when the payee of an in-house transfer is not resolved to an account, in which
 * case that attempt requested no booking (#19345). The use-case holds the payment in SENT_TO_CLEARING and
 * retries via the Temporal activity retry policy rather than self-settling without a confirmed booking.
 */
class SettlementUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * transaction-service refused the booking because the target cannot be credited.
 * Retrying the same booking cannot succeed (#19363).
 */
class SettlementRefusedException(message: String) : RuntimeException(message)
