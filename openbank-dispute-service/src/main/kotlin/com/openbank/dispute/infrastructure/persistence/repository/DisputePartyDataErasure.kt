// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.infrastructure.persistence.repository

import com.openbank.libs.gdpr.ErasureItem
import com.openbank.libs.gdpr.ErasureStep
import com.openbank.libs.gdpr.PartyDataErasure
import com.openbank.libs.gdpr.PartyErasureSteps
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/** Nothing is deleted: the two decided periods differ. Evidence is hash-chained, so redacting it would break its proof. */
@ApplicationScoped
class DisputePartyDataErasure : PartyDataErasure {

    override suspend fun erase(partyId: UUID): List<ErasureItem> = STEPS.erase(partyId)

    private companion object {
        const val QUESTION = "#15755: ADR-0118 says 5 years for disputes and complaints, governance.yaml says 7"
        const val OF_PARTY = "dispute_id IN (SELECT id FROM disputes WHERE party_id = ?1)"

        val STEPS = PartyErasureSteps(
            ErasureStep.pending("disputes", "party_id = ?1", QUESTION),
            ErasureStep.pending("dispute_evidence", OF_PARTY, QUESTION),
            ErasureStep.pending("dispute_timeline", OF_PARTY, QUESTION),
            // Complaints have no party id. A dispute_id of this party is enough. An account or
            // transaction link is used only when the complaint has no dispute_id and that id is
            // not also held by another party's dispute, so a shared account cannot cross subjects.
            ErasureStep.pending(
                "complaints",
                "$OF_PARTY OR (dispute_id IS NULL AND (" +
                    "account_id IN (SELECT account_id FROM disputes WHERE party_id = ?1) OR " +
                    "transaction_id IN (SELECT transaction_id FROM disputes WHERE party_id = ?1)" +
                    ") AND (account_id IS NULL OR account_id NOT IN (" +
                    "SELECT account_id FROM disputes WHERE party_id <> ?1" +
                    ")) AND (transaction_id IS NULL OR transaction_id NOT IN (" +
                    "SELECT transaction_id FROM disputes WHERE party_id <> ?1" +
                    ")))",
                QUESTION,
            ),
        )
    }
}
