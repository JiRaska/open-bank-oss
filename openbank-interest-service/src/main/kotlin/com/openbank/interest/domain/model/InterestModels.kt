// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.domain.model

import com.openbank.interest.domain.tax.TaxProfile
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import com.openbank.libs.domain.calendar.DayCount as KernelDayCount

enum class InterestRateType { FIXED, VARIABLE, TIERED }

/** The market index a VARIABLE rate follows (ADR-0314 D5). Closed on purpose: the risk engine needs a curve for each. */
enum class RateIndex { CZEONIA, PRIBOR_1M, PRIBOR_3M, PRIBOR_6M, ESTR, EURIBOR_3M }

/**
 * Lifecycle of one daily accrual.
 *
 * `ACCRUING` → `CAPITALIZING` → `CAPITALIZED` is the money path. `CAPITALIZING` is the **claim**:
 * `InterestService.capitalize` freezes the exact set of accruals it is about to credit BEFORE it
 * posts to the ledger, so the amount the ledger books and the amount the capitalization row records
 * can never diverge — see `InterestService.capitalize` for the crash/recovery argument.
 *
 * `REVERSED`/`SUSPENDED` are declared but have no writer yet.
 */
enum class AccrualStatus { ACCRUING, CAPITALIZING, CAPITALIZED, REVERSED, SUSPENDED }
enum class DayCount {
    ACT_365,
    ACT_360,
    ACT_ACT,
    THIRTY_360,
    ;

    /** The kernel convention this product vocabulary means (ISDA 2006 §4.16). */
    val convention: KernelDayCount
        get() = when (this) {
            ACT_365 -> KernelDayCount.ACT_365_FIXED
            ACT_360 -> KernelDayCount.ACT_360
            ACT_ACT -> KernelDayCount.ACT_ACT_ISDA
            THIRTY_360 -> KernelDayCount.THIRTY_360_BOND_BASIS
        }

    /**
     * Rate for the one-day accrual period `[accrualDate, accrualDate + 1)`:
     * `annualRate × yearFraction`, rounded once to 10 places HALF_UP. For ACT_365/ACT_360 this is
     * exactly the former `annualRate / 365|360`; ACT_ACT uses 1/366 on a leap-year day, and
     * THIRTY_360 books 0 on the 31st and 3 (2 in a leap year) days on the last day of February,
     * so a month's accruals sum to 30/360.
     */
    fun dailyRate(annualRate: BigDecimal, accrualDate: LocalDate): BigDecimal =
        convention.yearFraction(accrualDate, accrualDate.plusDays(1))
            .applyTo(annualRate, DAILY_RATE_SCALE, RoundingMode.HALF_UP)

    private companion object {
        const val DAILY_RATE_SCALE = 10
    }
}

data class InterestRateConfig(
    val id: UUID = UUID.randomUUID(),
    val productId: String,
    /** When set, this rate is an override for that single account, taking precedence over the
     *  product-level default (accountId == null). Lets a specific customer be granted interest on an
     *  otherwise non-interest-bearing account (e.g. a CURRENT account, which defaults to 0). */
    val accountId: UUID? = null,
    /** The currency this rate applies to. Rates are currency-specific — a CZK savings rate is not an
     *  EUR one — so resolution is (account/product, currency)-specific and an account can only accrue
     *  in a currency it has a rate config for (issue #1265). */
    val currency: String,
    val rateType: InterestRateType = InterestRateType.FIXED,
    val annualRate: BigDecimal,
    /** VARIABLE only: the index this rate follows. Set together with [spread] or not at all. */
    val rateIndex: RateIndex? = null,
    /** VARIABLE only: the margin over [rateIndex], as a decimal fraction like [annualRate]. */
    val spread: BigDecimal? = null,
    val minBalance: BigDecimal = BigDecimal.ZERO,
    val maxBalance: BigDecimal? = null,
    val dayCount: DayCount = DayCount.ACT_365,
    val effectiveFrom: LocalDate,
    val effectiveTo: LocalDate? = null,
    val active: Boolean = true,
    val createdAt: OffsetDateTime,
    val updatedAt: OffsetDateTime,
)

data class InterestAccrual(
    val id: UUID = UUID.randomUUID(),
    val accountId: UUID,
    val productId: String,
    val configId: UUID,
    val accrualDate: LocalDate,
    val balance: BigDecimal,
    val dailyRate: BigDecimal,
    val accruedAmount: BigDecimal,
    val currency: String = "EUR",
    val status: AccrualStatus = AccrualStatus.ACCRUING,
    /**
     * The `periodTo` this accrual was claimed for when it went `CAPITALIZING`, and null otherwise.
     *
     * It is what makes a claim recoverable: `capitalize(account, product, toDate)` completes an
     * in-flight claim only when [claimedPeriodTo] equals the requested `toDate`, because the period
     * end is part of the ledger idempotency key. Capitalizing a claimed set to a *different* period
     * end would mint a second key and post a SECOND journal for interest the first attempt may
     * already have booked.
     */
    val claimedPeriodTo: LocalDate? = null,
    /**
     * The tax profile resolved and frozen when this accrual went `CAPITALIZING`, and null otherwise
     * (also null for any claim already in flight when #1355's snapshot columns were added).
     *
     * It freezes the withholding computation the same way [claimedPeriodTo] freezes the accrual set:
     * a `capitalize()` retry after a crashed ledger post replays the ORIGINAL journal (the idempotency
     * key is amount-blind), so the withholding row it commits must recompute from the SAME profile —
     * not a freshly-resolved one that may have changed. `capitalizeSet` reads this on retry instead of
     * calling `TaxProfilePort.resolve` again (issue #1355). Falls back to a fresh resolve when null.
     */
    val claimedTaxProfile: TaxProfile? = null,
    /**
     * The gross decided when this accrual's set was claimed, and null otherwise (also null for a claim in
     * flight before V23). Frozen like [claimedTaxProfile]: a `capitalize()` retry replays it instead of
     * re-deciding, so neither a `decision-mode` change nor an IR refusal between the crashed attempt and the
     * retry can change the amount the ledger idempotently replays, or stall the recovery.
     */
    val claimedGrossAmount: BigDecimal? = null,
    /** Request classification frozen with the claim; null for legacy claims whose origin is unknown. */
    val claimedSynthetic: Boolean? = null,
    val capitalizedAt: OffsetDateTime? = null,
    val createdAt: OffsetDateTime,
)

data class InterestCapitalization(
    val id: UUID = UUID.randomUUID(),
    val accountId: UUID,
    val productId: String,
    val periodFrom: LocalDate,
    val periodTo: LocalDate,
    val totalAccrued: BigDecimal,
    /**
     * The amount actually credited to the customer. Per ADR-0033 §D this is the **net** amount
     * (`grossAmount − taxAmount`); for non-withheld credits it equals [grossAmount].
     */
    val capitalizedAmount: BigDecimal,
    /** Gross interest before withholding (the summed period accruals, scaled to currency minor units). */
    val grossAmount: BigDecimal = capitalizedAmount,
    /** Withholding tax retained at source (whole CZK, 0 when not withheld). ADR-0033 §B. */
    val taxAmount: BigDecimal = BigDecimal.ZERO,
    /** Net amount credited (= [capitalizedAmount]); carried explicitly for reporting clarity. */
    val netAmount: BigDecimal = capitalizedAmount,
    val currency: String = "EUR",
    val ledgerEntryId: UUID? = null,
    val createdAt: OffsetDateTime,
)

data class AccrualRequest(
    val accountId: UUID,
    val productId: String,
    val balance: BigDecimal,
    val currency: String = "EUR",
    val accrualDate: LocalDate,
)

data class AccrualSummary(
    val accountId: UUID,
    val totalAccrued: BigDecimal,
    val currency: String,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val accrualCount: Int,
)
