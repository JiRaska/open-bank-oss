// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.loyalty.infrastructure.persistence.repository

import com.openbank.libs.gdpr.ErasureItem
import com.openbank.libs.gdpr.ErasureStep
import com.openbank.libs.gdpr.PartyDataErasure
import com.openbank.libs.gdpr.PartyErasureSteps
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/** Anonymised in place (ADR-0282): the points stay as an obligation of the bank, without the person. */
@ApplicationScoped
class LoyaltyPartyDataErasure : PartyDataErasure {

    override suspend fun erase(partyId: UUID): List<ErasureItem> = STEPS.eraseAndRemember(partyId)

    private companion object {
        val STEPS = PartyErasureSteps(
            // The subquery runs once, so the rows of one party stay together under one new id.
            ErasureStep.anonymise("leaf_ledger_entry", "party_id = (SELECT gen_random_uuid())", "party_id = ?1"),
            ErasureStep.anonymise(
                "benefit_grant",
                "party_id = (SELECT gen_random_uuid()), idempotency_key = CAST(gen_random_uuid() AS text)",
                "party_id = ?1",
            ),
        )
    }
}
