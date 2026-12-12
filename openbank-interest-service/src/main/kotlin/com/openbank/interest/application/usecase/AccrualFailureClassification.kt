// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.interest.application.usecase

import com.openbank.interest.application.port.out.AccountSnapshot
import com.openbank.interest.application.port.out.LedgerPostingRejectedException
import com.openbank.interest.application.port.out.ProductIrDecisionRefusedException
import com.openbank.interest.domain.model.CatalogRevisionUnresolvableException
import com.openbank.interest.domain.model.RateConfigNotFoundException
import com.openbank.libs.close.AccountingDayClosed
import org.jboss.logging.Logger

internal enum class AccrualState { ACCRUED, SKIPPED, FAILED, UNAVAILABLE, IR_REFUSED }

internal data class AccountAccrualResult(val state: AccrualState, val reason: String? = null)

/**
 * How one account's thrown accrual counts in the daily run. No rate for the product is a configuration
 * fact (SKIPPED). An unresolvable catalog pin is FAILED, not skipped: the account accrued nothing, so
 * the run must read incomplete and the ledger hold the day instead of closing it without that interest
 * (ADR-0341/0342); it keeps its WARN. The counter is incremented once, in `InterestService.accrue`, for
 * every caller. A deterministic product-IR refusal (`decision-mode: ir`) is IR_REFUSED: counted, alerted,
 * nothing posted, kept apart from FAILED, and (like FAILED) reported so the ledger holds the day. Anything
 * else is FAILED.
 */
internal fun classifyAccrualFailure(account: AccountSnapshot, e: Throwable, log: Logger): AccountAccrualResult {
    val irRefusal = deterministicIrRefusal(e)
    if (irRefusal != null) {
        // ADR-0352 §9: never decided by the code the switch retired. Counted apart (metric + run outcome), logged at
        // ERROR, nothing accrued or posted; the run is not complete, so the ledger holds the day.
        log.errorf("accrual REFUSED by the product IR for account %s: %s", account.id, irRefusal.reason)
        return AccountAccrualResult(
            AccrualState.IR_REFUSED,
            "product IR refused account ${account.id}: ${irRefusal.reason}",
        )
    }
    return when (e) {
        is RateConfigNotFoundException -> AccountAccrualResult(AccrualState.SKIPPED)
        is CatalogRevisionUnresolvableException -> {
            log.warnf("accrual failed for account %s: %s", account.id, e.message)
            AccountAccrualResult(
                AccrualState.FAILED,
                "catalog revision unresolvable for account ${account.id}: ${e.message}",
            )
        }
        else -> AccountAccrualResult(
            AccrualState.FAILED,
            "accrual failed for account ${account.id}: ${e.message ?: e.javaClass.simpleName}",
        )
    }
}

/** A deterministic product-IR refusal anywhere in the cause chain (a transaction wrapper may wrap it), or null. */
internal fun deterministicIrRefusal(e: Throwable): ProductIrDecisionRefusedException? =
    generateSequence(e) { it.cause.takeIf { c -> c !== it } }
        .filterIsInstance<ProductIrDecisionRefusedException>()
        .firstOrNull { it.deterministic }

/** One pair's result inside `InterestService.capitalizeAllWithOutcome`. */
internal data class PairResult(
    val capitalized: Boolean,
    val closedDayReason: String? = null,
    val failureReason: String? = null,
    val irRefused: Boolean = false,
)

/**
 * How one pair's thrown capitalisation counts. The ledger's closed-day 409 (ADR-0342 D4), found anywhere in the
 * cause chain, is a refusal; a deterministic product-IR refusal is counted apart and also holds the day (the
 * gross is decided before the claim, so the accruals stay ACCRUING and nothing is posted); anything else FAILED.
 */
internal fun classifyCapitalizationFailure(e: Throwable): PairResult {
    if (deterministicIrRefusal(e) != null) return PairResult(capitalized = false, irRefused = true)
    val closedDay = generateSequence(e) { it.cause }
        .filterIsInstance<LedgerPostingRejectedException>()
        .firstOrNull { AccountingDayClosed.isClosedDayRejection(it.status, it.message) }
        ?.message
    return PairResult(
        capitalized = false,
        closedDayReason = closedDay,
        failureReason = (e.message ?: e.javaClass.simpleName).takeIf { closedDay == null },
    )
}
