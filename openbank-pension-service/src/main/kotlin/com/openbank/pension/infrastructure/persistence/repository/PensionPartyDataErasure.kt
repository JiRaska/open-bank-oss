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

/** Nothing is deleted: the period belongs to the pension law of the contract, and no pack states one yet. */
@ApplicationScoped
class PensionPartyDataErasure : PartyDataErasure {

    override suspend fun erase(partyId: UUID): List<ErasureItem> = STEPS.erase(partyId)

    private companion object {
        const val QUESTION = "#15755: which period applies? No product pack states the one ADR-0334 refers to"
        const val OF_PARTY = "contract_id IN " +
            "(SELECT contract_id FROM pension_contracts WHERE participant_party_id = ?1)"

        val STEPS = PartyErasureSteps(
            ErasureStep.pending("pension_contracts", "participant_party_id = ?1", QUESTION),
            ErasureStep.pending("pension_external_cap_usage", "participant_party_id = ?1", QUESTION),
            ErasureStep.pending("pension_onboarding_applications", "party_id = ?1", QUESTION),
            ErasureStep.pending("pension_suitability_assessments", "party_id = ?1", QUESTION),
            ErasureStep.pending("pension_transfer_requests", "party_id = ?1", QUESTION),
            ErasureStep.pending("pension_beneficiary_designations", OF_PARTY, QUESTION),
            ErasureStep.pending("pension_termination_notices", OF_PARTY, QUESTION),
            ErasureStep.pending("pension_payout_requests", OF_PARTY, QUESTION),
            ErasureStep.pending("pension_death_claims", OF_PARTY, QUESTION),
        )
    }
}
