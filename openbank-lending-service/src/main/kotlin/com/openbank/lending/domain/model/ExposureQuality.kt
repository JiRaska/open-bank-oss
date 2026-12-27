// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.domain.model

import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.lending.Ifrs9Stage
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime

/** A forbearance measure granted to a loan (CRR Art. 47b): its terms were modified on [grantedOn]. */
data class ForbearanceMeasure(
    val loanId: LoanId,
    /** The loan version the reschedule produced; together with [loanId] it identifies the measure. */
    val loanVersion: Long,
    val grantedOn: LocalDate,
    /** Whether the recorded assessment at grant was stage 3; null when the loan had none yet. */
    val wasNonPerforming: Boolean?,
    val grantedBy: String,
    val recordedAt: OffsetDateTime,
)

/**
 * The loan book's credit quality at [asOf] as it was RECORDED by that day's provisioning cycle
 * (#9888). Nothing is assessed here: a loan the cycle did not cover is counted in
 * [unassessedLoans], never given a classification.
 */
data class ExposureQualityReport(
    val asOf: LocalDate,
    /** The provisioning cycle's own evidence for [asOf]; null = no run recorded. */
    val cycleStatus: String?,
    val unassessedLoans: Long,
    /** Assessed loans with approved security in another currency; it is not in any line (no conversion here). */
    val loansWithForeignCurrencySecurity: Long,
    /** Loans whose reschedule was announced but has no recorded measure; they are not marked forborne. */
    val reschedulesWithoutMeasure: Long,
    val lines: List<ExposureQualityLine>,
)

/** Exposures that share every classification fact, summed. Amounts are in [currency], never converted. */
data class ExposureQualityLine(
    val currency: String,
    val stage: Ifrs9Stage,
    val daysPastDue: Int,
    /** At least one measure was granted on or before the report date. The domain holds no exit rule. */
    val forborne: Boolean,
    /** For a forborne line: was any measure granted while non-performing. Null = not known, or not forborne. */
    val nonPerformingBeforeForbearance: Boolean?,
    /** For a forborne line: was it assessed as stage 3 on any day from the first measure to the report date. */
    val nonPerformingSinceForbearance: Boolean,
    /** The credit loss came from the demonstration risk parameters, not a calibrated model. */
    val demonstrationModel: Boolean,
    val loans: Long,
    /** Outstanding principal. Accrued interest is not part of the provisioning record. */
    val outstandingPrincipal: BigDecimal,
    val expectedCreditLoss: BigDecimal,
    /** Approved, unreleased collateral, capped per loan at the carrying amount. */
    val collateralReceived: BigDecimal,
    /** Approved, unreleased guarantees, capped per loan at the carrying amount left after collateral. */
    val guaranteesReceived: BigDecimal,
)
