// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.LoanApplicationRepository
import com.openbank.lending.domain.model.OfficerDossier
import com.openbank.libs.domain.identifiers.LoanApplicationId
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

@ApplicationScoped
class OfficerDossierService(private val applications: LoanApplicationRepository) {
    fun dossier(id: UUID): Uni<OfficerDossier?> = applications.findById(LoanApplicationId(id))
        .map { application -> application?.let(OfficerDossier::from) }
}
