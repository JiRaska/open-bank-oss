// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.referral.infrastructure.persistence.repository

import com.openbank.libs.gdpr.ErasureItem
import com.openbank.libs.gdpr.ErasureStep
import com.openbank.libs.gdpr.PartyDataErasure
import com.openbank.libs.gdpr.PartyErasureSteps
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/** Anonymised in place (ADR-0282, ADR-0310). Only the erased side of a referral changes; the other person keeps theirs. */
@ApplicationScoped
class ReferralPartyDataErasure : PartyDataErasure {

    // One party may be a referrer on one row and a referee on another. Report both roles in one table total.
    override suspend fun erase(partyId: UUID): List<ErasureItem> =
        STEPS.eraseAndRemember(partyId).groupBy { it.dataset }.values.map { items ->
            items.first().copy(records = items.sumOf { it.records })
        }

    private companion object {
        const val ID = "CAST(CAST(?1 AS uuid) AS text)"

        // A surrogate is not a beneficiary. Close qualification in the very update that removes either identity.
        const val CLOSE_INVITE =
            "status = CASE status WHEN 'ISSUED' THEN 'EXPIRED' WHEN 'ATTRIBUTED' THEN 'REJECTED' ELSE status END"

        val STEPS = PartyErasureSteps(
            ErasureStep.anonymise(
                "referral_invite",
                // The referrer's key is client text. Each invite needs its own replacement under the unique index.
                "referrer_party_id = gen_random_uuid(), referral_link = NULL, " +
                    "idempotency_key = CAST(gen_random_uuid() AS text), $CLOSE_INVITE",
                "referrer_party_id = ?1",
            ),
            ErasureStep.anonymise(
                "referral_invite",
                "referee_party_id = gen_random_uuid(), $CLOSE_INVITE",
                "referee_party_id = ?1",
            ),
            ErasureStep.anonymise("referral_reward", "referrer_party_id = gen_random_uuid()", "referrer_party_id = ?1"),
            ErasureStep.anonymise("referral_reward", "referee_party_id = gen_random_uuid()", "referee_party_id = ?1"),
            // event_id stays: it makes a repeated account event a duplicate instead of a new fact.
            ErasureStep.anonymise(
                "referral_qualifying_fact",
                "party_id = gen_random_uuid(), source_ref = NULL",
                "party_id = ?1",
            ),
            ErasureStep.anonymise("referral_audit_event", "details = 'referee=erased'", "details = 'referee=' || $ID"),
            ErasureStep.anonymise("referral_audit_event", "actor = 'erased'", "actor = $ID"),
        )
    }
}
