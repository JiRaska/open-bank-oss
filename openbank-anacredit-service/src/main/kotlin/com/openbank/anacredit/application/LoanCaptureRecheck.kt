// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.anacredit.application

import com.openbank.anacredit.application.port.out.DebtorTypePort
import com.openbank.anacredit.application.port.out.LoanLifecyclePort
import com.openbank.anacredit.domain.model.LoanExposure
import com.openbank.anacredit.domain.model.LoanExposureCapture
import jakarta.enterprise.context.ApplicationScoped

/**
 * A stored capture as the facts known now show it. A loan that only a late fact reveals has no debtor type
 * yet, so it is looked up here: a household is out of scope and must not hold a complete month open.
 */
@ApplicationScoped
class LoanCaptureRecheck(private val lifecycle: LoanLifecyclePort, private val debtors: DebtorTypePort) {

    suspend fun recheck(capture: LoanExposureCapture): LoanExposureCapture {
        val checked = capture.checkedAgainst(lifecycle.lifecycleAt(capture.referenceDate))
        val types = debtors.typesOf(checked.exposures.filter { it.typeUnknownYet() }.map { it.debtorId })
        return checked.copy(
            exposures = checked.exposures.map { loan ->
                if (loan.typeUnknownYet()) loan.copy(debtorType = types[loan.debtorId]) else loan
            },
        )
    }

    private fun LoanExposure.typeUnknownYet() = !onLoanBook && debtorType == null
}
