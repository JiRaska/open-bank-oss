// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.consent.infrastructure.persistence.repository

import com.openbank.libs.gdpr.ErasureItem
import com.openbank.libs.gdpr.ErasureStep
import com.openbank.libs.gdpr.PartyDataErasure
import com.openbank.libs.gdpr.PartyErasureSteps
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/** Kept: the consent is the evidence of what was allowed (service document 06, 5 years after it ends). */
@ApplicationScoped
class ConsentPartyDataErasure : PartyDataErasure {

    override suspend fun erase(partyId: UUID): List<ErasureItem> = STEPS.erase(partyId)

    private companion object {
        const val EVIDENCE = "consent-service document 06-compliance: 5 years after the consent ends"
        const val DEVICE = "#15755: may the evidence keep the IP address and user agent, or only the consent itself?"
        const val OBJECTION = "#15755: no retention period is decided for objections to contact"

        val STEPS = PartyErasureSteps(
            ErasureStep.retain("consents", "party_id = ?1", EVIDENCE),
            ErasureStep.retain(
                "consent_accounts",
                "consent_id IN (SELECT id FROM consents WHERE party_id = ?1)",
                EVIDENCE,
            ),
            ErasureStep.pending(
                "consents",
                "party_id = ?1 AND (ip_address IS NOT NULL OR user_agent IS NOT NULL)",
                DEVICE,
                dataset = "consents.ip_address,user_agent",
            ),
            ErasureStep.pending("suppressions", "party_id = ?1", OBJECTION),
        )
    }
}
