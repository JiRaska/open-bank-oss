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
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/**
 * Contact stops: active enrolments end, and work that is queued but never ran is removed. History is kept and
 * reported, because the retention rules contradict each other and the owner has not decided (#15755).
 */
@ApplicationScoped
class CampaignPartyDataErasure(private val enrolments: EnrolmentRepository, private val journeys: JourneySignaller) :
    PartyDataErasure {

    /**
     * The signal only makes a running journey stop sooner. A journey whose signal is lost cannot send either:
     * delivery needs an active enrolment, and there is none after this.
     */
    override suspend fun erase(partyId: UUID): List<ErasureItem> {
        enrolments.listByParty(partyId).filter { it.state == EnrolmentState.ACTIVE }
            .forEach { journeys.signalConsentRevoked(it.campaignId, partyId) }
        return Panache.withTransaction {
            Panache.getSession().flatMap { session ->
                session.createNativeQuery<Any>(END_ENROLMENTS).setParameter(1, partyId).executeUpdate()
                    .flatMap { STEPS.on(session, partyId) }
            }
        }.awaitSuspending()
    }

    private companion object {
        const val QUESTION = "#15755: 5 years (governance.yaml) or removed at erasure (ADR-0240 D5)?"
        const val END_ENROLMENTS = "UPDATE enrolments SET state = 'TERMINATED_CONSENT_REVOKED', completed_at = now() " +
            "WHERE party_id = ?1 AND state = 'ACTIVE'"

        val STEPS = PartyErasureSteps(
            ErasureStep.delete("campaign_journey_start_intents", "party_id = ?1"),
            ErasureStep.delete("campaign_bulk_recipients", "party_id = ?1 AND state = 'PENDING'"),
            ErasureStep.pending(
                "campaign_bulk_recipients",
                "party_id = ?1",
                QUESTION,
                dataset = "campaign_bulk_recipients_processed",
            ),
            ErasureStep.pending("campaign_send_handoff_intents", "party_id = ?1", QUESTION),
            ErasureStep.pending("send_log", "party_id = ?1", QUESTION),
            ErasureStep.pending("enrolments", "party_id = ?1", QUESTION),
            ErasureStep.pending("campaign_bulk_runs", "cursor_party_id = ?1", QUESTION),
        )
    }
}
