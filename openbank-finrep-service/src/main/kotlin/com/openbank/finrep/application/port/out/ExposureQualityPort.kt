// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.application.port.out

import java.math.BigDecimal
import java.time.LocalDate

/**
 * Loans that share every recorded classification fact, summed by lending-service (#9888). Finrep
 * places them into template columns; it never decides whether a loan is non-performing or forborne.
 */
data class ExposureQualityLine(
    val currency: String,
    /** `STAGE_1`, `STAGE_2` or `STAGE_3`, from the provisioning record of the report date. */
    val stage: String,
    val daysPastDue: Int,
    val forborne: Boolean,
    /** Any forbearance measure granted while non-performing; null when lending does not know. */
    val nonPerformingBeforeForbearance: Boolean?,
    /** The forborne loan was in stage 3 on a day from its first measure to the report date. */
    val nonPerformingSinceForbearance: Boolean,
    val demonstrationModel: Boolean,
    val outstandingPrincipal: BigDecimal,
    val expectedCreditLoss: BigDecimal,
    val collateralReceived: BigDecimal,
    val guaranteesReceived: BigDecimal,
) {
    /** Stage 3 is lending's recorded default / credit-impaired state. */
    val nonPerforming: Boolean get() = stage == NON_PERFORMING_STAGE

    companion object {
        const val NON_PERFORMING_STAGE = LoanStage.STAGE_3
    }
}

data class ExposureQuality(
    val asOf: LocalDate,
    /** The provisioning cycle's status on [asOf]; null when no run was recorded. */
    val cycleStatus: String?,
    val unassessedLoans: Long,
    /** Loans with security in another currency than their own; that security is in no line. */
    val loansWithForeignCurrencySecurity: Long,
    /** Rescheduled loans without a recorded measure; they are not marked forborne. */
    val reschedulesWithoutMeasure: Long,
    val lines: List<ExposureQualityLine>,
)

/** The [result], or the data-gap reason there is none (never an error). */
data class ExposureQualityLookup(val result: ExposureQuality?, val unavailableReason: String?) {
    init {
        require((result == null) != (unavailableReason == null)) { "exactly one of result or reason" }
    }

    companion object {
        fun found(result: ExposureQuality) = ExposureQualityLookup(result, null)
        fun unavailable(reason: String) = ExposureQualityLookup(null, reason)
    }
}

/** Read-only view of the loan book's recorded credit quality (F 18.00, F 19.00). */
interface ExposureQualityPort {
    suspend fun exposureQualityAt(asOf: LocalDate): ExposureQualityLookup
}
