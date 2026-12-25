// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.usecase

import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.gdpr.ErasureReport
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
import com.openbank.party.domain.model.RejectedErasureReportException
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * GDPR Art. 17 erasure of one party (#15755, ADR-0118): what must be true before, and whether every
 * service answered after.
 *
 * One person can have several ids after a merge. The guards ask for all of them and the erasure covers all of
 * them. The guards ask other services and fail closed, because the erasure cannot be undone. They run before
 * the transaction; an account opened in between is not seen. The legal holds and the ids themselves are
 * checked again under the locks.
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

    /**
     * Erases every id of the person, or none, and returns the ids. Safe to repeat: a second erasure publishes
     * `PARTY_ERASED` again and every service answers again. [survivorId] is needed only when an earlier erasure
     * covered [partyId] but not the party it was merged into.
     */
    suspend fun erase(partyId: UUID, survivorId: UUID? = null): Set<UUID> {
        val ids = erasures.mergeGroup(partyId)
        val blockers = buildList {
            if (ids.any { accounts.findOpenAccounts(it).isNotEmpty() }) add(ErasureBlocker.OPEN_ACCOUNT)
            if (ids.any { protection.hasRequestInProgress(it) }) add(ErasureBlocker.REQUEST_IN_PROGRESS)
            if (ids.any { loans.hasOpenCredit(it) }) add(ErasureBlocker.OPEN_LOAN)
            if (ids.any { id -> erasures.holds(id).any { it.releasedAt == null } }) add(ErasureBlocker.LEGAL_HOLD)
        }
        if (blockers.isNotEmpty()) throw PartyErasureBlockedException(blockers)
        val at = clock.instant()
        if (!erasures.erase(ids.map { PartyEvents.erased(it, at) }, expectedServices, partyId, survivorId)) {
            throw PartyNotFoundException(partyId)
        }
        return ids
    }

    /**
     * Stores what one service did. Repeating it changes nothing. A service that is not expected to answer, a
     * party that was not erased and a time that has not come yet are refused.
     */
    suspend fun record(report: ErasureReport) {
        if (report.service !in expectedServices) {
            throw RejectedErasureReportException("${report.service} is not expected to answer")
        }
        if (maxOf(report.erasedAt, report.reportedAt) > clock.instant() + CLOCK_SKEW) {
            throw RejectedErasureReportException("the report of ${report.service} is dated in the future")
        }
        erasures.record(report)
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
        val CLOCK_SKEW: Duration = Duration.ofMinutes(5)
    }
}
