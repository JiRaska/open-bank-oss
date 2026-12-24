// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.domain.model

import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.RoundingPolicy
import com.openbank.libs.product.ir.RepaymentComponent
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What was known, at origination, about the product IR of the catalog revision a contract is pinned to. */
enum class ProductIrState {
    /** The revision carries a signed IR and its complete identity is pinned. */
    SIGNED,

    /** The revision was published WITHOUT IR. */
    NONE,

    /**
     * The revision carried an IR, but its answer did not give a complete signed identity (no signature, or a
     * malformed field). That is a defect in the published revision, and such a contract can never be compared.
     */
    INCOMPLETE,
}

/**
 * The product IR a contract was originated with (ADR-0352 §4). Where nothing was recorded the whole pin is
 * null, which means unknown: every contract that predates the pin. Unknown is never backfilled, and it is
 * neither [ProductIrState.NONE] nor [ProductIrState.INCOMPLETE], which are both recorded facts.
 */
data class ProductIrPin(val state: ProductIrState, val identity: ProductIrIdentity? = null) {
    init {
        require((state == ProductIrState.SIGNED) == (identity != null)) { "only a signed IR has an identity" }
    }

    companion object {
        val NO_IR = ProductIrPin(ProductIrState.NONE)
        val INCOMPLETE = ProductIrPin(ProductIrState.INCOMPLETE)

        fun signed(identity: ProductIrIdentity) = ProductIrPin(ProductIrState.SIGNED, identity)
    }
}

/** The five fields the publish-path signature covers. */
data class ProductIrIdentity(
    val productCode: String,
    val revisionId: UUID,
    val revisionNumber: Long,
    val irVersion: Int,
    val revisionHash: String,
) {
    init {
        require(productCode.isNotBlank() && productCode.length <= MAX_PRODUCT_CODE) { "invalid IR product code" }
        require(revisionNumber > 0 && irVersion > 0) { "IR revision number and version must be positive" }
        require(HASH.matches(revisionHash)) { "IR revision hash must be 64 lower-case hex characters" }
    }

    private companion object {
        const val MAX_PRODUCT_CODE = 128
        val HASH = Regex("^[0-9a-f]{64}$")
    }
}

/** One amount per component of a loan debt, at the scale of the currency's minor unit. */
data class ComponentAmounts(
    val fees: BigDecimal,
    val penalty: BigDecimal,
    val interest: BigDecimal,
    val principal: BigDecimal,
) {
    fun of(component: RepaymentComponent): BigDecimal = when (component) {
        RepaymentComponent.FEES -> fees
        RepaymentComponent.PENALTY -> penalty
        RepaymentComponent.INTEREST -> interest
        RepaymentComponent.PRINCIPAL -> principal
    }

    companion object {
        /** Every component named, so one that is missing is a compile error and not a silent zero. */
        inline fun build(amount: (RepaymentComponent) -> BigDecimal) = ComponentAmounts(
            fees = amount(RepaymentComponent.FEES),
            penalty = amount(RepaymentComponent.PENALTY),
            interest = amount(RepaymentComponent.INTEREST),
            principal = amount(RepaymentComponent.PRINCIPAL),
        )
    }
}

/** This amount at [currency]'s minor-unit scale. Evidence is never rounded: a finer amount is refused. */
fun BigDecimal.exactMinorUnits(currency: CurrencyCode): BigDecimal {
    val scaled = RoundingPolicy.MONEY_SCALE.round(this, currency)
    require(scaled.compareTo(this) == 0) { "amount is finer than the minor unit of ${currency.code}" }
    return scaled
}

/** What lending itself decided about a repayment. */
sealed interface LegacyRepaymentDecision {
    data class Split(val paid: ComponentAmounts) : LegacyRepaymentDecision

    /** Refused, because the amount is more than the components in the loan's order have due. */
    data object ExceedsDue : LegacyRepaymentDecision
}

/** One of lending's own repayment decisions, frozen so the product IR can decide it again later. */
data class RepaymentShadowInput(
    val id: UUID,
    val loanId: UUID,
    /** Null for a refusal: its transaction rolled back, so there is no repayment to point at. */
    val repaymentId: UUID?,
    val source: RepaymentSource,
    val pin: ProductIrPin?,
    val businessDate: LocalDate,
    val currency: String,
    val amount: BigDecimal,
    /** Due on [businessDate] BEFORE this repayment, from the schedule the split was computed on. */
    val due: ComponentAmounts,
    val decision: LegacyRepaymentDecision,
)
