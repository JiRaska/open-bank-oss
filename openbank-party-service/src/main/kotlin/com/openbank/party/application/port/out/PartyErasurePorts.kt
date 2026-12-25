// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.port.out

import com.openbank.libs.gdpr.ErasureReport
import com.openbank.party.domain.model.PartyErasureHold
import com.openbank.party.domain.model.PartyErasureStatus
import com.openbank.party.domain.model.PartyEvent
import java.time.Instant
import java.util.UUID

interface PartyErasureRepository {
    /**
     * Every id of the same person: the party, the one it was merged into, and all that were merged into either,
     * over any number of steps. A merge moves nothing in other services, so a loan stays under its old id.
     */
    suspend fun mergeGroup(partyId: UUID): Set<UUID>

    /**
     * Erases the parties of [events], a whole [mergeGroup], in ONE transaction: for each the row, its files,
     * payees and consent projection, the request, party-service's own report and the event. All rows are
     * locked first. Refuses when one of them has a hold in force, or when a merge has changed the group since
     * the caller asked for it. False when there is no such party.
     *
     * [requested] is the id that the caller named. When it was erased before and the party it was merged into
     * was not, the caller has to name that party in [survivorId]. A [survivorId] that is not the surviving
     * party is always refused.
     */
    suspend fun erase(
        events: List<PartyEvent>,
        expectedServices: Set<String>,
        requested: UUID,
        survivorId: UUID?,
    ): Boolean

    /** For one id, with what is still missing for the other ids of its [mergeGroup]. */
    suspend fun status(partyId: UUID): PartyErasureStatus?

    /**
     * Idempotent: the first answer of a service to an erasure stays. Refuses a report about a party that was
     * not erased, or about a later erasure than the last one.
     */
    suspend fun record(report: ErasureReport)

    /** Erasures that ran before [before], counted per service that has not answered them. */
    suspend fun missingSince(before: Instant): Map<String, Long>

    /** Answers that keep data without a decided retention period, counted per service. */
    suspend fun pendingDecisions(): Map<String, Long>

    /** False when there is no such party. */
    suspend fun placeHold(hold: PartyErasureHold): Boolean

    /** Null when the party has no such hold. Releasing a released hold changes nothing. */
    suspend fun releaseHold(partyId: UUID, holdId: UUID, by: String, at: Instant): PartyErasureHold?

    suspend fun holds(partyId: UUID): List<PartyErasureHold>
}

interface PartyErasureMetricsPort {
    fun measured(services: Set<String>, missing: Map<String, Long>, pendingDecision: Map<String, Long>)
}
