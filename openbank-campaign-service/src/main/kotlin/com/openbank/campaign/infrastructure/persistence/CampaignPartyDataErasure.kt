// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.campaign.infrastructure.persistence

import com.openbank.campaign.application.port.out.EnrolmentRepository
import com.openbank.campaign.application.port.out.JourneySignaller
import com.openbank.campaign.domain.model.EnrolmentState
import com.openbank.libs.gdpr.ErasureItem
import com.openbank.libs.gdpr.ErasureStep
import com.openbank.libs.gdpr.PartyDataErasure
import com.openbank.libs.gdpr.PartyErasureSteps
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/** Deleted, as ADR-0240 D5 decides for attribution rows. What prepares or stops a contact goes with them. */
@ApplicationScoped
class CampaignPartyDataErasure(private val enrolments: EnrolmentRepository, private val journeys: JourneySignaller) :
    PartyDataErasure {

    /**
     * The signal only makes a running journey stop sooner. A journey whose signal is lost cannot send either:
     * delivery needs an active enrolment, and that row is gone.
     */
    override suspend fun erase(partyId: UUID): List<ErasureItem> {
        enrolments.listByParty(partyId).filter { it.state == EnrolmentState.ACTIVE }
            .forEach { journeys.signalConsentRevoked(it.campaignId, partyId) }
        return STEPS.erase(partyId)
    }

    private companion object {
        val STEPS = PartyErasureSteps(
            ErasureStep.delete("campaign_journey_start_intents", "party_id = ?1"),
            ErasureStep.delete("campaign_send_handoff_intents", "party_id = ?1"),
            ErasureStep.delete("campaign_bulk_recipients", "party_id = ?1"),
            ErasureStep.delete("send_log", "party_id = ?1"),
            ErasureStep.delete("enrolments", "party_id = ?1"),
            // A running bulk run still needs its cursor; the run moves it past this party by itself.
            ErasureStep.anonymise(
                "campaign_bulk_runs",
                "cursor_party_id = NULL",
                "cursor_party_id = ?1 AND state = 'COMPLETED'",
            ),
        )
    }
}
