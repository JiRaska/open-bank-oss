// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.usecase

import com.openbank.libs.domain.identifiers.Ids
import com.openbank.party.application.port.out.PartyAccountGuardPort
import com.openbank.party.application.port.out.PartyErasureMetricsPort
import com.openbank.party.application.port.out.PartyErasureRepository
import com.openbank.party.application.port.out.PartyLoanGuardPort
import com.openbank.party.application.port.out.PartyProtectionGuardPort
import com.openbank.party.domain.model.ErasureBlocker
import com.openbank.party.domain.model.ErasureHoldReason
import com.openbank.party.domain.model.PartyErasureBlockedException
import com.openbank.party.domain.model.PartyErasureHold
import com.openbank.party.domain.model.PartyErasureStatus
import com.openbank.party.domain.model.PartyEvents
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * GDPR Art. 17 erasure of one party (#15755, ADR-0118): what must be true before, and whether every
 * service answered after.
 *
 * The guards ask other services and fail closed, because the erasure cannot be undone. They also ask for the
 * parties merged into this one, whose accounts and loans may still carry the old id. They run before
 * the transaction; an account opened in between is not seen. A legal hold is checked again under the lock.
 */
@ApplicationScoped
class PartyErasureService(
    private val erasures: PartyErasureRepository,
    private val accounts: PartyAccountGuardPort,
    private val protection: PartyProtectionGuardPort,
    private val loans: PartyLoanGuardPort,
    private val metrics: PartyErasureMetricsPort,
    private val clock: Clock,
    @ConfigProperty(name = "openbank.party.erasure.expected-services") expected: List<String>,
) {
    private val expectedServices = expected.map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    /** Safe to repeat: a second erasure publishes `PARTY_ERASED` again and every service answers again. */
    suspend fun erase(partyId: UUID) {
        val ids = erasures.withPredecessors(partyId)
        val blockers = buildList {
            if (ids.any { accounts.findOpenAccounts(it).isNotEmpty() }) add(ErasureBlocker.OPEN_ACCOUNT)
            if (ids.any { protection.hasRequestInProgress(it) }) add(ErasureBlocker.REQUEST_IN_PROGRESS)
            if (ids.any { loans.hasOpenCredit(it) }) add(ErasureBlocker.OPEN_LOAN)
            if (ids.any { id -> erasures.holds(id).any { it.releasedAt == null } }) add(ErasureBlocker.LEGAL_HOLD)
        }
        if (blockers.isNotEmpty()) throw PartyErasureBlockedException(blockers)
        if (!erasures.erase(partyId, PartyEvents.erased(partyId, clock.instant()), expectedServices)) {
            throw PartyNotFoundException(partyId)
        }
    }

    suspend fun status(partyId: UUID): PartyErasureStatus? = erasures.status(partyId)

    suspend fun placeHold(partyId: UUID, reason: ErasureHoldReason, reference: String, by: String): PartyErasureHold {
        require(reference.isNotBlank() && reference.length <= MAX_REFERENCE) {
            "reference must have 1 to $MAX_REFERENCE characters"
        }
        val hold = PartyErasureHold(Ids.randomId(), partyId, reason, reference.trim(), by, clock.instant())
        if (!erasures.placeHold(hold)) throw PartyNotFoundException(partyId)
        return hold
    }

    suspend fun releaseHold(partyId: UUID, holdId: UUID, by: String): PartyErasureHold? =
        erasures.releaseHold(partyId, holdId, by, clock.instant())

    suspend fun holds(partyId: UUID): List<PartyErasureHold> = erasures.holds(partyId)

    /** Publishes how many erasures are older than [grace] and still lack an answer, per service. */
    suspend fun measure(grace: Duration) =
        metrics.measured(expectedServices, erasures.missingSince(clock.instant() - grace), erasures.pendingDecisions())

    private companion object {
        const val MAX_REFERENCE = 100
    }
}
