// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.LoanApplicationRepository
import com.openbank.lending.domain.model.LoanApplication
import com.openbank.libs.domain.identifiers.LoanApplicationId
import com.openbank.libs.domain.money.Money
import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

class OfficerDossierServiceTest {
    private val applications = mockk<LoanApplicationRepository>()
    private val service = OfficerDossierService(applications)

    @Test
    fun `returns null when the application does not exist`() {
        val id = LoanApplicationId.random()
        every { applications.findById(id) } returns Uni.createFrom().nullItem<LoanApplication>()

        assertThat(service.dossier(id.value).await().indefinitely()).isNull()
    }

    @Test
    fun `returns the persisted application as a dossier`() {
        val id = LoanApplicationId.random()
        val application = LoanApplication(
            id = id,
            partyId = UUID.randomUUID(),
            requestedAmount = Money.of(BigDecimal("10000"), "CZK"),
            nominalAnnualRate = BigDecimal("0.1"),
            termPeriods = 12,
            firstDueDate = LocalDate.of(2027, 1, 1),
            proposedBy = "officer",
            createdAt = OffsetDateTime.parse("2026-12-15T10:00:00Z"),
        )
        every { applications.findById(id) } returns Uni.createFrom().item(application)

        assertThat(service.dossier(id.value).await().indefinitely()?.applicationId).isEqualTo(id.value)
    }
}
