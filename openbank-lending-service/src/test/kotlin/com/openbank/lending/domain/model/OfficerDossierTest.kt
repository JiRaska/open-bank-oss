// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
package com.openbank.lending.domain.model

import com.openbank.libs.domain.identifiers.LoanApplicationId
import com.openbank.libs.domain.money.Money
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

class OfficerDossierTest {

    private val applicationId = LoanApplicationId.random()

    private fun application() = LoanApplication(
        id = applicationId,
        partyId = UUID.fromString("00000000-0000-0000-0000-000000000042"),
        requestedAmount = Money.of(BigDecimal("180000.00"), "CZK"),
        nominalAnnualRate = BigDecimal("0.089"),
        termPeriods = 60,
        firstDueDate = LocalDate.of(2027, 1, 1),
        proposedBy = "sandbox-officer",
        createdAt = OffsetDateTime.parse("2026-12-15T10:00:00Z"),
        jurisdiction = "CZ",
        productType = "CONSUMER",
        packVersion = 3,
        verifiedIncomeMonthly = Money.of(BigDecimal("65000.00"), "CZK"),
        existingDebtServiceMonthly = Money.of(BigDecimal("5000.00"), "CZK"),
        decisionOutcome = "REFER",
        decisionReasons = "INCOME_UNVERIFIED:starter-af-income",
        decisionMatchedRules = "starter-af-income",
        policyVersions = "AFFORDABILITY=3",
        decisionDsti = BigDecimal("0.31"),
        decisionDti = BigDecimal("0.20"),
    )

    @Test
    fun `dossier exposes exact source values and immutable engine outcome`() {
        val dossier = OfficerDossier.from(application())

        assertThat(dossier.applicationId).isEqualTo(applicationId.value)
        assertThat(dossier.policy.outcome).isEqualTo("REFER")
        assertThat(dossier.policy.reasons).containsExactly("INCOME_UNVERIFIED")
        assertThat(dossier.fact("/financial/requestedAmount")?.value).isEqualTo("180000.00")
        assertThat(dossier.fact("/financial/verifiedIncomeMonthly")?.value).isEqualTo("65000.00")
        assertThat(dossier.fact("/policy/outcome")?.value).isEqualTo("REFER")
        assertThat(dossier.openItems).isEmpty()
    }

    @Test
    fun `missing financial and policy evidence becomes explicit open items`() {
        val dossier = OfficerDossier.from(
            application().copy(
                verifiedIncomeMonthly = null,
                decisionOutcome = null,
                decisionReasons = null,
            ),
        )

        assertThat(dossier.policy.outcome).isEqualTo("UNKNOWN")
        assertThat(dossier.fact("/financial/verifiedIncomeMonthly")).isNull()
        assertThat(dossier.openItems.map { it.code }).contains(
            "VERIFIED_INCOME_MISSING",
            "ENGINE_OUTCOME_MISSING",
        )
        assertThat(dossier.openItems.map { it.disposition }.distinct()).containsExactly("REFER")
    }
}
