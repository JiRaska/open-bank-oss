// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.factoring.domain.model

import java.math.BigDecimal
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.util.Locale

private const val SCALE = 2

// The database keeps amounts as NUMERIC(19,2).
private const val INTEGER_DIGITS = 17L

@JvmInline
value class Money private constructor(val amount: BigDecimal) : Comparable<Money> {
    init {
        require(amount.scale() == SCALE) { "Money must have exactly two decimal places" }
        require(amount.signum() >= 0) { "Money cannot be negative" }
    }

    operator fun plus(other: Money): Money = Money(amount + other.amount)

    operator fun minus(other: Money): Money = Money(amount - other.amount)

    override operator fun compareTo(other: Money): Int = amount.compareTo(other.amount)

    override fun toString(): String = "$amount CZK"

    companion object {
        val ZERO = Money(BigDecimal.ZERO.setScale(SCALE))

        operator fun invoke(amount: String, currency: String): Money {
            require(currency == "CZK") { "PoC supports CZK only" }
            val value = BigDecimal(amount)
            // Checked before any scaling: an exponent such as 1E+30000000 would expand to millions of digits.
            require(value.precision() - value.scale().toLong() <= INTEGER_DIGITS) { "Money is too large" }
            // Rounding here would silently change what somebody typed; a calculation rounds before it gets here.
            require(value.stripTrailingZeros().scale() <= SCALE) { "Money has at most two decimal places" }
            return Money(value.setScale(SCALE))
        }

        fun czk(amount: String): Money = Money(amount, "CZK")
    }
}

data class FundingTerms(val advanceRate: BigDecimal, val feeRate: BigDecimal) {
    init {
        require(advanceRate > BigDecimal.ZERO && advanceRate <= BigDecimal.ONE) {
            "Advance rate must be in (0, 1]"
        }
        require(feeRate >= BigDecimal.ZERO && feeRate < BigDecimal.ONE) {
            "Fee rate must be in [0, 1)"
        }
        require(feeRate <= BigDecimal.ONE - advanceRate) {
            "Fee cannot exceed the reserve retained from the invoice"
        }
    }
}

data class FundingQuote(val advance: Money, val fee: Money, val reserve: Money, val reserveRelease: Money)

enum class ReceivableStatus {
    SUBMITTED,
    VERIFIED,
    APPROVED,
    FUNDING_PENDING,
    FUNDED,
    RECOURSE_PENDING,
    RECOURSED,
    SETTLED,
}

/**
 * One identity for the ways people write the same invoice number: `INV-1`, `inv 1` and `INV/1` are equal.
 * Separators become a single dash instead of disappearing, so `1/23` and `12/3` stay different.
 */
fun invoiceKey(invoiceNumber: String): String =
    INVOICE_TOKEN.findAll(Normalizer.normalize(invoiceNumber, Normalizer.Form.NFKC).uppercase(Locale.ROOT))
        .joinToString("-") { it.value }

private val INVOICE_TOKEN = Regex("""\p{L}+|\p{N}+""")

data class Receivable(
    val id: String,
    val facilityId: String,
    val sellerId: String,
    val debtorIco: String,
    val invoiceNumber: String,
    val originalValue: Money,
    val dueDate: LocalDate,
    val status: ReceivableStatus = ReceivableStatus.SUBMITTED,
    val verifiedBy: String? = null,
    val approvedBy: String? = null,
    val fundedAmount: Money = Money.ZERO,
    val outstandingValue: Money = originalValue,
    val collectedAmount: Money = Money.ZERO,
    val creditedAmount: Money = Money.ZERO,
    val recourseAmount: Money = Money.ZERO,
    val fundingJournalId: String? = null,
    val fundingRecordOnlyId: String? = null,
    val version: Long = 0,
    /**
     * True once this service posted the funding with the retained reserve on the reserve payable.
     * Receivables funded before that keep their reserve on deposit control, so nothing may debit
     * the payable for them.
     */
    val reserveOnPayable: Boolean = false,
) {
    init {
        require(id.isNotBlank() && facilityId.isNotBlank() && sellerId.isNotBlank()) { "Identifiers are required" }
        require(debtorIco.matches(Regex("[0-9]{8}"))) { "Debtor ICO must contain eight digits" }
        require(invoiceKey(invoiceNumber).isNotEmpty()) { "Invoice number needs a letter or a digit" }
        require(originalValue > Money.ZERO) { "Invoice value must be positive" }
    }

    companion object {
        fun new(
            id: String,
            facilityId: String,
            sellerId: String,
            debtorIco: String,
            invoiceNumber: String,
            originalValue: Money,
            dueDate: LocalDate,
        ): Receivable = Receivable(id, facilityId, sellerId, debtorIco, invoiceNumber, originalValue, dueDate)
    }
}

data class Facility(val id: String, val sellerId: String, val creditLimit: Money, val terms: FundingTerms) {
    init {
        require(sellerId.isNotBlank()) { "Seller is required" }
        require(creditLimit > Money.ZERO) { "Facility limit must be positive" }
    }
}

data class DebtorLimit(val debtorIco: String, val creditLimit: Money, val version: Long = 1) {
    init {
        require(debtorIco.matches(Regex("[0-9]{8}"))) { "Debtor ICO must contain eight digits" }
        require(creditLimit > Money.ZERO) { "Debtor limit must be positive" }
    }
}

data class Receipt(
    val id: String,
    val externalId: String,
    val amount: Money,
    val allocatedAmount: Money = Money.ZERO,
    val version: Long = 0,
) {
    val unallocated: Money get() = amount - allocatedAmount

    init {
        require(externalId.isNotBlank()) { "External receipt ID is required" }
        require(amount > Money.ZERO && allocatedAmount >= Money.ZERO && allocatedAmount <= amount) {
            "Receipt allocation must be between zero and its amount"
        }
    }
}

data class Allocation(
    val id: String,
    val receiptId: String,
    val receivableId: String,
    val amount: Money,
    val journalId: String? = null,
    val recordOnlyId: String? = null,
)

data class FactoringEvent(
    val id: String,
    val aggregateId: String,
    val type: String,
    val actor: String,
    val details: String,
    val occurredAt: Instant,
)
