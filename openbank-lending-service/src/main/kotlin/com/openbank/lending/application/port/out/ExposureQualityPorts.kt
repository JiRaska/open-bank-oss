// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.port.out

import com.openbank.lending.domain.model.ExposureQualityReport
import com.openbank.lending.domain.model.ForbearanceMeasure
import io.smallrye.mutiny.Uni
import java.time.LocalDate

/** Granted forbearance measures. Append-only: a measure is a fact about the day it was granted. */
interface ForbearanceMeasureRepository {
    /** Idempotent per (loan, loan version). */
    fun record(measure: ForbearanceMeasure): Uni<Unit>
}

/** Read side of the recorded credit quality of the book. */
interface ExposureQualityRepository {
    fun reportAt(asOf: LocalDate): Uni<ExposureQualityReport>
}
