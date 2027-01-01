// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.port.out

import com.openbank.lending.domain.model.AllowanceMovementReport
import com.openbank.lending.domain.model.ExposureQualityReport
import com.openbank.lending.domain.model.ForbearanceMeasure
import io.smallrye.mutiny.Uni
import java.time.LocalDate

/** Granted forbearance measures. */
interface ForbearanceMeasureRepository {
    /**
     * One row per (loan, loan version). The version moves only when a reschedule completes, so a second
     * call for the same pair is a retry of one that did not, and its facts replace the abandoned ones.
     */
    fun record(measure: ForbearanceMeasure): Uni<Unit>
}

/** Read side of the recorded credit quality of the book. */
interface ExposureQualityRepository {
    fun reportAt(asOf: LocalDate): Uni<ExposureQualityReport>
}

/** Read side of the recorded loss allowance and its releases. */
interface AllowanceMovementRepository {
    /** Both dates are inclusive. */
    fun movements(from: LocalDate, to: LocalDate): Uni<AllowanceMovementReport>
}
