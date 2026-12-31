// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.infrastructure.persistence.repository

import com.openbank.libs.gdpr.ErasureItem
import com.openbank.libs.gdpr.ErasureStep
import com.openbank.libs.gdpr.PartyDataErasure
import com.openbank.libs.gdpr.PartyErasureSteps
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/** Read-only inventory of participant, contract and employer links pending product-specific retention decisions. */
@ApplicationScoped
class PensionPartyDataErasure : PartyDataErasure {

    override suspend fun erase(partyId: UUID): List<ErasureItem> = STEPS.erase(partyId)

    private companion object {
        const val QUESTION = "#15755: determine the applicable product rules, record class, retention period and start"
        const val CONTRACTS = "(SELECT contract_id FROM pension_contracts WHERE participant_party_id = ?1)"
        const val OF_PARTY = "contract_id IN $CONTRACTS"

        fun ofContract(table: String) = ErasureStep.pending(table, OF_PARTY, QUESTION)

        val STEPS = PartyErasureSteps(
            ErasureStep.pending("pension_contracts", "participant_party_id = ?1", QUESTION),
            ErasureStep.pending("pension_external_cap_usage", "participant_party_id = ?1", QUESTION),
            ErasureStep.pending("pension_onboarding_applications", "party_id = ?1", QUESTION),
            ErasureStep.pending("pension_suitability_assessments", "party_id = ?1", QUESTION),
            ErasureStep.pending("pension_transfer_requests", "party_id = ?1", QUESTION),
            // The employer may be a person as well.
            ErasureStep.pending("pension_employer_enrolments", "employer_party_id = ?1 OR $OF_PARTY", QUESTION),
            ErasureStep.pending("pension_contributions", "employer_party_id = ?1 OR $OF_PARTY", QUESTION),
            ErasureStep.pending("pension_unmatched_payments", "resolved_contract_id IN $CONTRACTS", QUESTION),
            ofContract("pension_strategy_elections"),
            ofContract("pension_contribution_schedule_changes"),
            ofContract("pension_contract_references"),
            ofContract("pension_beneficiary_designations"),
            ofContract("pension_payment_mandates"),
            ofContract("pension_payment_instructions"),
            ofContract("pension_fund_order_plans"),
            ofContract("pension_incentive_claims"),
            ofContract("pension_incentive_ledger"),
            ofContract("pension_state_contribution_returns"),
            ofContract("pension_state_contribution_return_months"),
            ofContract("pension_tax_year_certificates"),
            ofContract("pension_annual_statements"),
            ofContract("pension_termination_notices"),
            ofContract("pension_payout_requests"),
            ofContract("pension_annuity_purchases"),
            ofContract("pension_death_claims"),
        )
    }
}
