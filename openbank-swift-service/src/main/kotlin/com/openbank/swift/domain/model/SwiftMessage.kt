// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.domain.model

import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.Money
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.UUID

enum class SwiftMessageType { MT103, MT202, MT900, MT910, MT940, MT950, MT199 }
enum class SwiftStatus {
    PENDING,
    VALIDATED,
    SENT,
    ACKNOWLEDGED,
    REJECTED,
    FAILED,
    COMPLETED,
    ;

    /** An operator may reject only from here. Every other state already has its result. */
    val canBeRejected: Boolean get() = this == VALIDATED || this == SENT

    /** Only a message that was sent has an answer to record. Acknowledging a held one would end its hold (#15724). */
    val canBeAcknowledged: Boolean get() = this == SENT
}
enum class SwiftPriority { NORMAL, URGENT, SYSTEM }

data class SwiftMessage(
    val id: UUID,
    val idempotencyKey: String,
    val messageType: SwiftMessageType,
    val senderBic: String,
    val receiverBic: String,
    val transactionReference: String,
    val relatedReference: String?,
    val valueDate: String, // YYYYMMDD
    /**
     * The kernel [Money] (#11604): currency and amount in one value, held at the currency's own
     * minor-unit scale (EUR 2, JPY 0, KWD 3). Built at the API boundary, so a message that exists
     * always carries an ISO 4217 currency with a minor unit.
     */
    val amount: Money,
    val orderingCustomerAccount: String?,
    val orderingCustomerAccountId: UUID?,
    val orderingCustomerName: String?,
    val beneficiaryAccount: String,
    val beneficiaryName: String,
    val remittanceInfo: String?,
    val chargeCode: String, // OUR, SHA, BEN
    val priority: SwiftPriority,
    val status: SwiftStatus,
    val rawMt: String?, // raw SWIFT MT message
    val ackReceivedAt: Instant?,
    val rejectionReason: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val version: Long = 0,
    /**
     * Set before the MT103 is handed to the scheme. Non-null means the message may already have
     * been sent, so it must not be submitted again (#19437).
     */
    val schemeDispatchedAt: Instant? = null,
    /** The customer who submitted the payment through customer-edge. Null for any other submitter. */
    val customerPartyId: UUID? = null,
    /** When a person let a held message go on (#15724). The bounded retry then counts from here. */
    val releaseWindowStartedAt: Instant? = null,
    /** Login account that created the message, and its person id if the token named one (#15724). */
    val createdBy: String? = null,
    val createdByPerson: String? = null,
) {
    /** ISO 4217 code of [amount], upper case — the `currency` column and wire field. */
    val currency: String get() = amount.currency.code

    /**
     * [amount] in the currency's minor units (cents for EUR, yen for JPY, fils for KWD) — the
     * `amount_minor_units` column. Exact: a [Money] is always at its currency's scale.
     */
    val amountMinorUnits: Long get() = amount.amount.unscaledValue().longValueExact()

    fun validate(): List<String> = buildList {
        if (senderBic.length !in 8..11) add("Invalid sender BIC: $senderBic")
        if (receiverBic.length !in 8..11) add("Invalid receiver BIC: $receiverBic")
        if (transactionReference.isBlank()) add("Transaction reference required")
        if (!amount.isPositive()) add("Amount must be positive")
        // An MT103 debits a customer account, so the message must name it (#15724).
        if (messageType == SwiftMessageType.MT103 && orderingCustomerAccountId == null) {
            add("orderingCustomerAccountId is required for MT103")
        }
        if (chargeCode !in setOf("OUR", "SHA", "BEN")) add("Invalid charge code: $chargeCode")
        try {
            LocalDate.parse(valueDate, VALUE_DATE_FORMAT)
        } catch (_: DateTimeParseException) {
            add("Invalid valueDate '$valueDate': must be YYYYMMDD")
        }
    }

    companion object {
        /**
         * The [Money] a stored `amount_minor_units` + `currency` pair denotes, read at the
         * currency's own minor unit (not a fixed two decimals).
         */
        fun moneyOfMinorUnits(minorUnits: Long, currency: String): Money {
            val code = CurrencyCode.of(currency)
            return Money(BigDecimal.valueOf(minorUnits, code.defaultFractionDigits), code)
        }

        private val VALUE_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd")
    }
}
