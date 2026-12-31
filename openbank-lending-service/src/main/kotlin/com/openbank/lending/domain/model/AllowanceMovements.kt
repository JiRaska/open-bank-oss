// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.domain.model

import com.openbank.libs.lending.Ifrs9Stage
import java.math.BigDecimal
import java.time.LocalDate

/**
 * How the recorded loss allowance moved between the end of the day before [from] and the end of [to]
 * (#9889). Read from the provisioning records and the recorded releases; nothing is assessed here.
 * What the records cannot tell apart is counted, never estimated.
 *
 * The amounts are what lending recorded and queued for the ledger, not what the ledger booked: a posting
 * that was never delivered is in here, and the postings of a ledger backfill (#10746) carry its cut-over
 * date there while the assessments here keep their own. Two more dates can differ by design: a release
 * recorded with the UTC day counts here from the day of its assessment, one day after the ledger's date,
 * and a void that needed a second request counts from the date of the first.
 */
data class AllowanceMovementReport(
    val from: LocalDate,
    val to: LocalDate,
    /** The provisioning cycle's own evidence for [to]; null = no run recorded. */
    val cycleStatus: String?,
    /** Loans on the book at [to] without an assessment for that day: their latest earlier one stands. */
    val unassessedLoans: Long,
    /** Ended loans whose allowance has no recorded release. It stays in the closing balance. */
    val endedLoansWithoutRelease: Long,
    /** Loans whose latest assessment used another risk-parameter model than their opening or first one. */
    val loansWithModelChange: Long,
    /** Loans granted a forbearance measure in the period; the effect is inside the credit risk change. */
    val loansModified: Long,
    /** Loans in the lines whose latest assessment used the demonstration risk parameters. */
    val loansOnDemonstrationModel: Long,
    val lines: List<AllowanceMovementLine>,
    val transfers: List<StageTransferLine>,
)

/**
 * The movements of one stage. [opening] and [closing] are balances and never negative; every other
 * amount is signed, positive when it raises the allowance, and they sum to `closing - opening`. A loan
 * that changed stage leaves its old stage and enters its new one through [creditRiskChange].
 */
data class AllowanceMovementLine(
    val currency: String,
    val stage: Ifrs9Stage,
    val opening: BigDecimal,
    /** First assessment of loans disbursed in the period. */
    val origination: BigDecimal,
    /** First assessment of loans disbursed earlier, which had no allowance record at opening. */
    val firstAssessment: BigDecimal,
    val creditRiskChange: BigDecimal,
    /** Released because the loan was repaid, settled, unwound or voided. */
    val derecognition: BigDecimal,
    /** Released because the loan was written off. */
    val writeOff: BigDecimal,
    val closing: BigDecimal,
)

/** Loans assessed on the closing day in another stage than at opening, or than when first assessed. */
data class StageTransferLine(
    val currency: String,
    val fromStage: Ifrs9Stage,
    val toStage: Ifrs9Stage,
    val loans: Long,
    /** Outstanding principal on the closing day; accrued interest is not part of the record. */
    val outstandingPrincipal: BigDecimal,
)
