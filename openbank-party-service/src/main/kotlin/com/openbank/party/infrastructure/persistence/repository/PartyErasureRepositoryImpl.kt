// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.gdpr.ErasureAction
import com.openbank.libs.gdpr.ErasureItem
import com.openbank.libs.gdpr.ErasureReport
import com.openbank.party.application.port.out.PartyErasureRepository
import com.openbank.party.domain.model.ErasureHoldReason
import com.openbank.party.domain.model.PartyErasureHold
import com.openbank.party.domain.model.PartyErasureHoldConflictException
import com.openbank.party.domain.model.PartyErasureStatus
import com.openbank.party.domain.model.PartyEvent
import com.openbank.party.infrastructure.persistence.entity.PartyErasureHoldEntity
import com.openbank.party.infrastructure.persistence.entity.PartyErasureRequestEntity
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

    // UNION, not UNION ALL: it drops ids already found, so a cycle in the data still ends.
    override suspend fun withPredecessors(partyId: UUID): Set<UUID> = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.createNativeQuery(
                "WITH RECURSIVE ids(id) AS (SELECT CAST(?1 AS uuid) UNION " +
                    "SELECT p.party_id FROM parties p JOIN ids ON p.merged_into = ids.id) SELECT id FROM ids",
                UUID::class.java,
            ).setParameter(1, partyId).resultList
        }
    }.awaitSuspending().toSet()

    override suspend fun erase(id: UUID, event: PartyEvent, expectedServices: Set<String>): Boolean = tx { session ->
        val rows = PartyErasureRows(session, id)
        val records = PartyErasureRecords(session, objectMapper)
        rows.lockParty().flatMap { party ->
            if (party == null) {
                Uni.createFrom().item(false)
            } else {
                rows.refuseWhenHeld()
                    .chain { _ -> rows.erase() }
                    .chain { items ->
                        parties.anonymize(party)
                        val report = ErasureReport(SELF, id, event.occurredAt, event.occurredAt, ANONYMISED + items)
                        records.saveRequest(id, event.occurredAt, expectedServices)
                            .chain { _ -> records.saveReport(report) }
                    }
                    .chain { _ -> parties.appendInTransaction(event) }
                    .replaceWith(true)
            }
        }
    }

    override suspend fun status(partyId: UUID): PartyErasureStatus? = Panache.withSession {
        Panache.getSession().flatMap { PartyErasureRecords(it, objectMapper).status(partyId) }
    }.awaitSuspending()

    override suspend fun record(report: ErasureReport) {
        tx { session -> PartyErasureRecords(session, objectMapper).saveReport(report).replaceWith(true) }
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
        "SELECT service, count(*) FROM party_erasure_outcomes WHERE pending_decision GROUP BY service",
    )

    override suspend fun placeHold(hold: PartyErasureHold): Boolean = tx { session ->
        PartyErasureRows(session, hold.partyId).lockParty()
            .chain { party -> session.find(PartyErasureRequestEntity::class.java, hold.partyId).map { party to it } }
            .chain { (party, erased) ->
                if (erased != null) throw PartyErasureHoldConflictException("The party has already been erased")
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

    private suspend fun countPerService(sql: String, vararg parameters: Any): Map<String, Long> = Panache.withSession {
        Panache.getSession().flatMap { session ->
            val query = session.createNativeQuery(sql, Array<Any>::class.java)
            parameters.forEachIndexed { i, value -> query.setParameter(i + 1, value) }
            query.resultList
        }
    }.awaitSuspending().associate { row -> row[0] as String to (row[1] as Number).toLong() }
}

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

private val ANONYMISED = listOf(ErasureItem("parties", ErasureAction.ANONYMISED, 1))
