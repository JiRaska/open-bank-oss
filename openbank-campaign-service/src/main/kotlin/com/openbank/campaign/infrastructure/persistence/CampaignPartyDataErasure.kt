// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.campaign.infrastructure.persistence

import com.openbank.campaign.application.port.out.JourneySignaller
import com.openbank.libs.gdpr.ErasedParties
import com.openbank.libs.gdpr.ErasureItem
import com.openbank.libs.gdpr.ErasureStep
import com.openbank.libs.gdpr.PartyDataErasure
import com.openbank.libs.gdpr.PartyErasureSteps
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/**
 * Contact stops: active enrolments end, work that a journey start or a bulk run could still pick up is
 * removed, and a later enrolment of this party is refused ([ErasedParties]). History is kept and
 * reported, because the retention rules contradict each other and the owner has not decided (#15755).
 */
@ApplicationScoped
class CampaignPartyDataErasure(private val journeys: JourneySignaller) : PartyDataErasure {

    /**
     * The signal only makes a running journey stop sooner. A journey whose signal is lost cannot send either:
     * every channel asks [ErasedParties] before it hands anything off.
     */
    override suspend fun erase(partyId: UUID): List<ErasureItem> {
        startedJourneys(partyId).forEach { journeys.signalConsentRevoked(it, partyId) }
        return Panache.withTransaction {
            Panache.getSession().flatMap { session ->
                ErasedParties.remember(session, partyId)
                    .chain { _ ->
                        session.createNativeQuery<Any>(END_ENROLMENTS).setParameter(1, partyId).executeUpdate()
                    }
                    .chain { _ -> STEPS.on(session, partyId) }
            }
        }.awaitSuspending()
    }

    /** Also those that a start or a bulk run left without an enrolment. */
    private suspend fun startedJourneys(partyId: UUID): List<UUID> = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.createNativeQuery(STARTED_JOURNEYS, String::class.java).setParameter("partyId", partyId).resultList
        }
    }.awaitSuspending().map(UUID::fromString)

    private companion object {
        val STARTED_JOURNEYS = """
            SELECT CAST(campaign_id AS text) FROM enrolments WHERE party_id = :partyId AND state = 'ACTIVE'
            UNION SELECT CAST(campaign_id AS text) FROM campaign_journey_start_intents WHERE party_id = :partyId
            UNION SELECT CAST(run.campaign_id AS text) FROM campaign_bulk_recipients AS recipient
                JOIN campaign_bulk_runs AS run ON run.id = recipient.run_id
                WHERE recipient.party_id = :partyId AND recipient.state IN ('STARTING', 'FAILED')
        """.trimIndent()
        const val QUESTION = "#15755: 5 years (governance.yaml) or removed at erasure (ADR-0240 D5)?"

        // A resumed run admits every one of these. ADMITTED and SKIPPED are the only final states.
        const val ADMISSIBLE = "party_id = ?1 AND state IN ('PENDING', 'STARTING', 'FAILED')"
        const val END_ENROLMENTS = "UPDATE enrolments SET state = 'TERMINATED_CONSENT_REVOKED', completed_at = now() " +
            "WHERE party_id = ?1 AND state = 'ACTIVE'"

        val STEPS = PartyErasureSteps(
            ErasureStep.delete("campaign_journey_start_intents", "party_id = ?1"),
            ErasureStep.delete("campaign_bulk_recipients", ADMISSIBLE),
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
