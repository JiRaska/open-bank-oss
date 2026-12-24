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
     * The party and every party merged into it, directly or through another one. A merge moves nothing in
     * other services: a loan of the duplicate stays under the duplicate's id.
     */
    suspend fun withPredecessors(partyId: UUID): Set<UUID>

    /**
     * Erases the party in ONE transaction: the row, its files, payees and consent projection, the
     * request, party-service's own report and the outbox event. Refuses under the row lock when a hold
     * is in force, so a hold placed at the same moment is not missed. False when there is no such party.
     */
    suspend fun erase(id: UUID, event: PartyEvent, expectedServices: Set<String>): Boolean

    suspend fun status(partyId: UUID): PartyErasureStatus?

    /** Idempotent. An answer older than the stored one is ignored. */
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
