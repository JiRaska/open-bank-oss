// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.gdpr.ErasureReport
import com.openbank.party.application.port.out.PartyErasureRepository
import com.openbank.party.domain.model.ErasureHoldReason
import com.openbank.party.domain.model.MergedPartyErasure
import com.openbank.party.domain.model.PartyErasureGroupChangedException
import com.openbank.party.domain.model.PartyErasureHold
import com.openbank.party.domain.model.PartyErasureHoldConflictException
import com.openbank.party.domain.model.PartyErasureStatus
import com.openbank.party.domain.model.PartyErasureSurvivorNotConfirmedException
import com.openbank.party.domain.model.PartyEvent
import com.openbank.party.domain.model.PartyStatus
import com.openbank.party.domain.model.RejectedErasureReportException
import com.openbank.party.infrastructure.persistence.entity.PartyEntity
import com.openbank.party.infrastructure.persistence.entity.PartyErasureHoldEntity
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.LockModeType
import org.hibernate.reactive.mutiny.Mutiny
import java.time.Instant
import java.util.UUID

@ApplicationScoped
class PartyErasureRepositoryImpl(private val parties: PartyRepositoryImpl, private val objectMapper: ObjectMapper) :
    PartyErasureRepository {

    override suspend fun mergeGroup(partyId: UUID): Set<UUID> =
        Panache.withSession { Panache.getSession().flatMap { PartyMergeGroup(it).of(partyId) } }.awaitSuspending()

    override suspend fun erase(
        events: List<PartyEvent>,
        expectedServices: Set<String>,
        requested: UUID,
        survivorId: UUID?,
    ): Boolean = tx { session ->
        val group = PartyMergeGroup(session)
        val ids = events.map { it.aggregateId }.toSet()
        group.lock(ids).chain { locked ->
            if (locked.isEmpty()) {
                Uni.createFrom().item(false)
            } else {
                // Read again under the locks: a merge needs both of its rows, so from here on nobody can join.
                group.of(ids.first()).chain { now ->
                    if (now != ids || locked.size != ids.size) throw PartyErasureGroupChangedException()
                    val byId = locked.associateBy { it.partyId }
                    refuseUnconfirmedSurvivor(byId, requested, survivorId)
                    events.fold(Uni.createFrom().item(true)) { done, event ->
                        done.chain { _ ->
                            eraseOne(session, byId.getValue(event.aggregateId), event, expectedServices)
                        }
                    }
                }
            }
        }
    }

    private fun eraseOne(session: Mutiny.Session, party: PartyEntity, event: PartyEvent, expected: Set<String>) =
        PartyErasureRows(session, party.partyId).let { rows ->
            val records = PartyErasureRecords(session, objectMapper)
            rows.refuseWhenHeld()
                .chain { _ ->
                    parties.anonymize(party)
                    rows.erase()
                }
                .chain { items ->
                    val at = event.occurredAt
                    records.saveRequest(party.partyId, at, expected)
                        .chain { _ ->
                            records.saveReport(ErasureReport(SELF, party.partyId, at, at, items))
                        }
                }
                .chain { _ -> parties.appendInTransaction(event) }
                .replaceWith(true)
        }

    override suspend fun status(partyId: UUID): PartyErasureStatus? = Panache.withSession {
        Panache.getSession().flatMap { session ->
            val records = PartyErasureRecords(session, objectMapper)
            PartyMergeGroup(session).of(partyId).chain { ids ->
                val none = Uni.createFrom().item(emptyList<MergedPartyErasure>())
                (ids - partyId).sorted().fold(none) { done, other ->
                    done.chain { list -> records.status(other).map { list + MergedPartyErasure(other, it?.missing) } }
                }
            }.chain { others -> records.status(partyId).map { it?.copy(mergedParties = others) } }
        }
    }.awaitSuspending()

    override suspend fun record(report: ErasureReport) {
        tx { session ->
            val records = PartyErasureRecords(session, objectMapper)
            records.isAnswerable(report).chain { answerable ->
                if (!answerable) {
                    throw RejectedErasureReportException("party ${report.partyId} was not erased at ${report.erasedAt}")
                }
                records.saveReport(report)
            }.replaceWith(true)
        }
    }

    override suspend fun missingSince(before: Instant): Map<String, Long> = countPerService(
        "SELECT s.service, count(*) FROM party_erasure_requests r " +
            "CROSS JOIN LATERAL unnest(string_to_array(r.expected_services, ',')) AS s(service) " +
            "WHERE r.erased_at < ?1 AND NOT EXISTS (SELECT 1 FROM party_erasure_outcomes o " +
            "WHERE o.party_id = r.party_id AND o.service = s.service AND o.erased_at >= r.erased_at) " +
            "GROUP BY s.service",
        before,
    )

    override suspend fun pendingDecisions(): Map<String, Long> = countPerService(
        "SELECT service, count(*) FROM (SELECT DISTINCT ON (party_id, service) service, pending_decision " +
            "FROM party_erasure_outcomes ORDER BY party_id, service, erased_at DESC) latest " +
            "WHERE pending_decision GROUP BY service",
    )

    override suspend fun placeHold(hold: PartyErasureHold): Boolean = tx { session ->
        PartyErasureRows(session, hold.partyId).lockParty().chain { party ->
            if (party?.status == PartyStatus.CLOSED.name) {
                throw PartyErasureHoldConflictException("The party has already been erased")
            }
            if (party == null) {
                Uni.createFrom().item(false)
            } else {
                session.persist(hold.toEntity()).replaceWith(true)
            }
        }
    }

    override suspend fun releaseHold(partyId: UUID, holdId: UUID, by: String, at: Instant): PartyErasureHold? =
        Panache.withTransaction {
            Panache.getSession().flatMap { session ->
                session.find(PartyErasureHoldEntity::class.java, holdId, LockModeType.PESSIMISTIC_WRITE)
            }.map { hold ->
                hold?.takeIf { it.partyId == partyId }?.also {
                    if (it.releasedAt == null) {
                        it.releasedBy = by
                        it.releasedAt = at
                    }
                }?.toDomain()
            }
        }.awaitSuspending()

    override suspend fun holds(partyId: UUID): List<PartyErasureHold> = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.createQuery(
                "from PartyErasureHoldEntity where partyId = ?1 order by placedAt",
                PartyErasureHoldEntity::class.java,
            ).setParameter(1, partyId).resultList
        }
    }.awaitSuspending().map { it.toDomain() }
}

private suspend fun countPerService(sql: String, vararg parameters: Any): Map<String, Long> = Panache.withSession {
    Panache.getSession().flatMap { session ->
        val query = session.createNativeQuery(sql, Array<Any>::class.java)
        parameters.forEachIndexed { i, value -> query.setParameter(i + 1, value) }
        query.resultList
    }
}.awaitSuspending().associate { row -> row[0] as String to (row[1] as Number).toLong() }

private suspend fun tx(work: (Mutiny.Session) -> Uni<Boolean>): Boolean =
    Panache.withTransaction { Panache.getSession().flatMap(work) }.awaitSuspending()

private fun PartyErasureHold.toEntity() = PartyErasureHoldEntity().also {
    it.holdId = id
    it.partyId = partyId
    it.reason = reason.name
    it.reference = reference
    it.placedBy = placedBy
    it.placedAt = placedAt
}

private fun PartyErasureHoldEntity.toDomain() = PartyErasureHold(
    holdId,
    partyId,
    ErasureHoldReason.valueOf(reason),
    reference,
    placedBy,
    placedAt,
    releasedBy,
    releasedAt,
)

private const val SELF = "openbank-party-service"

private fun refuseUnconfirmedSurvivor(group: Map<UUID, PartyEntity>, requested: UUID, stated: UUID?) {
    val survivor = group.values.singleOrNull { it.mergedInto == null } ?: return
    val survivorInUse = survivor.status != PartyStatus.CLOSED.name
    val erasedBefore = group.getValue(requested).status == PartyStatus.CLOSED.name
    val confirmed = if (stated == null) !(erasedBefore && survivorInUse) else stated == survivor.partyId
    if (!confirmed) throw PartyErasureSurvivorNotConfirmedException(survivor.partyId)
}
