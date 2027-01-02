// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.domain.model

import com.openbank.libs.domain.money.Money
import java.time.OffsetDateTime
import java.util.UUID

enum class SctInstStatus {
    PENDING,
    PROCESSING,
    SETTLED,
    REJECTED,
    TIMEOUT,
    RECALLED,
}

data class SctInstPayment(
    val id: Long = 0,
    val paymentId: UUID = UUID.randomUUID(),
    val idempotencyKey: String,
    val status: SctInstStatus = SctInstStatus.PENDING,
    val debtorAccountId: UUID,
    val debtorIban: String,
    val debtorName: String,
    val creditorIban: String,
    val creditorName: String,
    val creditorBic: String?,
    /** Always a valid kernel [Money]: built at the inbound boundary, never rounded (#11604). */
    val amount: Money,
    val remittanceInfo: String?,
    val endToEndId: String,
    val executionTimeoutAt: OffsetDateTime?,
    val settledAt: OffsetDateTime?,
    val recalledAt: OffsetDateTime?,
    val recallReason: String?,
    val rejectReason: String?,
    val rejectDetail: String?,
    val submittedAt: OffsetDateTime?,
    val createdAt: OffsetDateTime,
    val updatedAt: OffsetDateTime,
    val synthetic: Boolean = false,
    /**
     * True once screening cleared this payment for scheme submission. A screening hold stays
     * false so a later retry of the same idempotency key does not submit it.
     */
    val schemeCleared: Boolean = false,
    /**
     * Set before the scheme call. Non-null means the payment may already have been sent and
     * must not be submitted again. Cleared only when the gateway proves nothing left.
     */
    val schemeDispatchedAt: OffsetDateTime? = null,
    /** Verified staff tenant at first submission. Unknown for legacy and third-party payments. */
    val originatingTenant: String? = null,
) {
    /** ISO 4217 code of [amount], the spelling every outbound contract carries. */
    val currency: String get() = amount.currency.code
}
