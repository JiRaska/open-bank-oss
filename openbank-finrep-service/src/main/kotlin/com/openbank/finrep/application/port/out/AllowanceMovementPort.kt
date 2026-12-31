// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.application.port.out

import java.math.BigDecimal
import java.time.LocalDate

/** IFRS 9 stage as lending records it. */
enum class LoanStage { STAGE_1, STAGE_2, STAGE_3 }

/**
 * The movements of one currency and stage over a period, summed by lending-service (#9889). [opening]
 * and [closing] are balances. The other amounts are signed, positive when they raise the allowance,
 * and sum to `closing - opening`.
 */
data class AllowanceMovementLine(
    val currency: String,
    val stage: LoanStage,
    val opening: BigDecimal,
    /** First assessment of loans disbursed in the period. */
    val origination: BigDecimal,
    /** First assessment of loans disbursed earlier, which had no allowance record at opening. */
    val firstAssessment: BigDecimal,
    /** Includes the effect of a loan leaving its old stage and entering its new one. */
    val creditRiskChange: BigDecimal,
    val derecognition: BigDecimal,
    val writeOff: BigDecimal,
    val closing: BigDecimal,
)

/** Principal of the loans that ended the period in another stage than they started it in. */
data class StageTransferLine(
    val currency: String,
    val fromStage: LoanStage,
    val toStage: LoanStage,
    val outstandingPrincipal: BigDecimal,
)

data class AllowanceMovements(
    val from: LocalDate,
    val to: LocalDate,
    /** The provisioning cycle's status on [to]; null when no run was recorded. */
    val cycleStatus: String?,
    /** Loans without an assessment on [to]; their latest earlier one stands in the figures. */
    val unassessedLoans: Long,
    /** Ended loans whose allowance has no recorded release; it is still in the closing balance. */
    val endedLoansWithoutRelease: Long,
    val loansWithModelChange: Long,
    val loansModified: Long,
    val loansOnDemonstrationModel: Long,
    val lines: List<AllowanceMovementLine>,
    val transfers: List<StageTransferLine>,
)

/** The [result], or the data-gap reason there is none (never an error). */
data class AllowanceMovementLookup(val result: AllowanceMovements?, val unavailableReason: String?) {
    init {
        require((result == null) != (unavailableReason == null)) { "exactly one of result or reason" }
    }

    companion object {
        fun found(result: AllowanceMovements) = AllowanceMovementLookup(result, null)
        fun unavailable(reason: String) = AllowanceMovementLookup(null, reason)
    }
}

/** Read-only view of the recorded movements of the loan loss allowance (F 12.01, F 12.02). */
interface AllowanceMovementPort {
    suspend fun allowanceMovements(from: LocalDate, to: LocalDate): AllowanceMovementLookup
}
