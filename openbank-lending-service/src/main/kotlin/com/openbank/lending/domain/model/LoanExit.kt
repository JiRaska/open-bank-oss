// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.domain.model

import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** How the borrower ends the loan early: against a settlement quote, or by statutory withdrawal (ADR-0215). */
enum class LoanExitKind { SETTLEMENT, WITHDRAWAL }

/** One ledger posting of an exit. Zero means there is nothing to post. */
data class LoanExitPart(val amount: Money, val postingReference: String)

/**
 * The committed intent of an early exit, and afterwards its receipt. Like a [LoanRepayment], the amounts
 * and references are fixed when the row is written and a retry replays them: the ledger answers a repeated
 * reference with the first journal and does not compare amounts.
 */
data class LoanExit(
    val loanId: LoanId,
    val kind: LoanExitKind,
    /** The quote a [LoanExitKind.SETTLEMENT] was accepted against. */
    val quoteId: UUID?,
    val principal: LoanExitPart,
    /** Early-repayment compensation, or the interest for the days the money was drawn. */
    val charge: LoanExitPart,
    /** The bank accounting day the amounts were decided on; the value date of both postings. */
    val businessDate: LocalDate,
    val requestedBy: String,
    val requestedAt: OffsetDateTime,
    /** The request's synthetic taint, so that a recovery carries it on. */
    val synthetic: Boolean = false,
    val completedAt: OffsetDateTime? = null,
)
