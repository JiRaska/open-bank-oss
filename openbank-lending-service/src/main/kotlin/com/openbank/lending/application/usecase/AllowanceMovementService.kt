// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.`in`.AllowanceMovementUseCase
import com.openbank.lending.application.port.out.AllowanceMovementRepository
import com.openbank.lending.domain.model.AllowanceMovementReport
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import java.time.LocalDate

/** Reads the recorded allowance movements back; assesses nothing and writes nothing. */
@ApplicationScoped
class AllowanceMovementService(private val allowances: AllowanceMovementRepository) : AllowanceMovementUseCase {
    override fun allowanceMovements(from: LocalDate, to: LocalDate): Uni<AllowanceMovementReport> {
        require(!from.isAfter(to)) { "'from' must not be after 'to'" }
        return allowances.movements(from, to)
    }
}
