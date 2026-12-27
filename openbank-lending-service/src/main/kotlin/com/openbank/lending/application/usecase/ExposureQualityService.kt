// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.`in`.ExposureQualityUseCase
import com.openbank.lending.application.port.out.ExposureQualityRepository
import com.openbank.lending.domain.model.ExposureQualityReport
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import java.time.LocalDate

/** Reads the recorded credit quality back; assesses nothing and writes nothing. */
@ApplicationScoped
class ExposureQualityService(private val exposures: ExposureQualityRepository) : ExposureQualityUseCase {
    override fun exposureQuality(asOf: LocalDate): Uni<ExposureQualityReport> = exposures.reportAt(asOf)
}
