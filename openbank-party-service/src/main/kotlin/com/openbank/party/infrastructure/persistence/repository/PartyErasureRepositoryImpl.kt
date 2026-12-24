// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.gdpr.ErasureAction
import com.openbank.libs.gdpr.ErasureItem
import com.openbank.libs.gdpr.ErasureReport
import com.openbank.libs.gdpr.ErasureReportJson
import com.openbank.party.application.port.out.PartyErasureRepository
import com.openbank.party.domain.model.ErasureBlocker
import com.openbank.party.domain.model.ErasureHoldReason
import com.openbank.party.domain.model.PartyErasureBlockedException
import com.openbank.party.domain.model.PartyErasureHold
import com.openbank.party.domain.model.PartyErasureHoldConflictException
import com.openbank.party.domain.model.PartyErasureStatus
import com.openbank.party.domain.model.PartyEvent
import com.openbank.party.infrastructure.persistence.entity.PartyEntity
import com.openbank.party.infrastructure.persistence.entity.PartyErasureHoldEntity
import com.openbank.party.infrastructure.persistence.entity.PartyErasureOutcomeEntity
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
class PartyErasureRepositoryImpl(
    private val parties: PartyRepositoryImpl,
    private val objectMapper: ObjectMapper,
) : PartyErasureRepository {

    override suspend fun erase(id: UUID, event: PartyEvent, expectedServices: Set<String>): Boolean = tx { session ->
        lockParty(session, id).flatMap { party ->
            if (party == null) {
                Uni.createFrom().item(false)
            } else {
                refuseWhenHeld(session, id)
                    .chain { _ -> deleteOwnedRows(session, id) }
                    .chain { deleted -> retainedRows(session, id).map { deleted + it } }
                    .chain { items ->
                        parties.anonymize(party)
                        val report = ErasureReport(SELF, id, event.occurredAt, event.occurredAt, ANONYMISED + items)
                        saveRequest(session, id, event.occurredAt, expectedServices)
                            .chain { _ -> saveReport(session, report) }
                    }
                    .chain { _ -> parties.appendInTransaction(event) }
                    .replaceWith(true)
            }
        }
    }

    override suspend fun status(partyId: UUID): PartyErasureStatus? = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.find(PartyErasureRequestEntity::class.java, partyId).flatMap { request ->
                if (request == null) {
                    Uni.createFrom().nullItem()
                } else {
                    outcomes(session, partyId).map { request.toStatus(it) }
                }
            }
        }
    }.awaitSuspending()

    override suspend fun record(report: ErasureReport) {
        tx { session -> saveReport(session, report).replaceWith(true) }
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
        lockParty(session, hold.partyId)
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

    private suspend fun tx(work: (Mutiny.Session) -> Uni<Boolean>): Boolean =
        Panache.withTransaction { Panache.getSession().flatMap(work) }.awaitSuspending()

    private fun lockParty(session: Mutiny.Session, id: UUID): Uni<PartyEntity?> =
        session.createQuery("from PartyEntity where partyId = ?1", PartyEntity::class.java)
            .setParameter(1, id).setLockMode(LockModeType.PESSIMISTIC_WRITE).singleResultOrNull

    private fun refuseWhenHeld(session: Mutiny.Session, id: UUID): Uni<Long> =
        count(session, "party_erasure_holds WHERE party_id = ?1 AND released_at IS NULL", id).invoke { active ->
            if (active > 0) throw PartyErasureBlockedException(listOf(ErasureBlocker.LEGAL_HOLD))
        }

    /** One statement after another: a Hibernate Reactive session does not run two at a time. */
    private fun deleteOwnedRows(session: Mutiny.Session, id: UUID): Uni<List<ErasureItem>> =
        DELETED.fold(Uni.createFrom().item(emptyList())) { done, table ->
            done.chain { items ->
                session.createNativeQuery<Any>("DELETE FROM $table WHERE party_id = ?1").setParameter(1, id)
                    .executeUpdate().map { items + ErasureItem(table, ErasureAction.ERASED, it.toLong()) }
            }
        }

    private fun retainedRows(session: Mutiny.Session, id: UUID): Uni<List<ErasureItem>> =
        RETAINED.fold(Uni.createFrom().item(emptyList())) { done, (table, link) ->
            done.chain { items ->
                count(session, "$table WHERE $link", id).map { rows ->
                    if (rows == 0L) {
                        items
                    } else {
                        items + ErasureItem(table, ErasureAction.RETAINED_PENDING_DECISION, rows, NO_PERIOD)
                    }
                }
            }
        }

    private fun saveRequest(session: Mutiny.Session, id: UUID, erasedAt: Instant, expected: Set<String>): Uni<Int> =
        session.createNativeQuery<Any>(
            "INSERT INTO party_erasure_requests (party_id, erased_at, expected_services) VALUES (?1, ?2, ?3) " +
                "ON CONFLICT (party_id) DO UPDATE SET erased_at = excluded.erased_at, " +
                "expected_services = excluded.expected_services",
        ).setParameter(1, id).setParameter(2, erasedAt).setParameter(3, expected.sorted().joinToString(","))
            .executeUpdate()

    private fun saveReport(session: Mutiny.Session, report: ErasureReport): Uni<Int> =
        session.createNativeQuery<Any>(
            "INSERT INTO party_erasure_outcomes " +
                "(party_id, service, erased_at, reported_at, pending_decision, items) " +
                "VALUES (?1, ?2, ?3, ?4, ?5, ?6) ON CONFLICT (party_id, service) DO UPDATE SET " +
                "erased_at = excluded.erased_at, reported_at = excluded.reported_at, " +
                "pending_decision = excluded.pending_decision, items = excluded.items " +
                "WHERE party_erasure_outcomes.erased_at <= excluded.erased_at",
        ).setParameter(1, report.partyId).setParameter(2, report.service).setParameter(3, report.erasedAt)
            .setParameter(4, report.reportedAt)
            .setParameter(5, report.items.any { it.action == ErasureAction.RETAINED_PENDING_DECISION })
            .setParameter(6, ErasureReportJson.write(objectMapper, report))
            .executeUpdate()

    private fun outcomes(session: Mutiny.Session, id: UUID): Uni<List<PartyErasureOutcomeEntity>> =
        session.createQuery(
            "from PartyErasureOutcomeEntity where partyId = ?1 order by service",
            PartyErasureOutcomeEntity::class.java,
        ).setParameter(1, id).resultList

    private fun count(session: Mutiny.Session, from: String, id: UUID): Uni<Long> =
        session.createNativeQuery("SELECT count(*) FROM $from", java.lang.Long::class.java)
            .setParameter(1, id).singleResult.map { it.toLong() }

    private suspend fun countPerService(sql: String, vararg parameters: Any): Map<String, Long> = Panache.withSession {
        Panache.getSession().flatMap { session ->
            val query = session.createNativeQuery(sql, Array<Any>::class.java)
            parameters.forEachIndexed { i, value -> query.setParameter(i + 1, value) }
            query.resultList
        }
    }.awaitSuspending().associate { row -> row[0] as String to (row[1] as Number).toLong() }

    private fun PartyErasureRequestEntity.toStatus(rows: List<PartyErasureOutcomeEntity>): PartyErasureStatus {
        val current = rows.filter { it.erasedAt >= erasedAt }
        return PartyErasureStatus(
            partyId = partyId,
            erasedAt = erasedAt,
            reports = current.map { ErasureReportJson.read(objectMapper, it.items) },
            missing = expectedServices.split(',').filter { it.isNotEmpty() } - current.map { it.service }.toSet(),
        )
    }

    private fun PartyErasureHold.toEntity() = PartyErasureHoldEntity().also {
        it.holdId = id
        it.partyId = partyId
        it.reason = reason.name
        it.reference = reference
        it.placedBy = placedBy
        it.placedAt = placedAt
    }

    private fun PartyErasureHoldEntity.toDomain() = PartyErasureHold(
        holdId, partyId, ErasureHoldReason.valueOf(reason), reference, placedBy, placedAt, releasedBy, releasedAt,
    )

    private companion object {
        const val SELF = "openbank-party-service"

        val ANONYMISED = listOf(ErasureItem("parties", ErasureAction.ANONYMISED, 1))

        // Copies and conveniences: the uploaded files (kyc-service holds the reviewed evidence), the saved
        // payees, and the projection of a consent that consent-service owns.
        val DELETED = listOf("party_document_files", "party_payees", "party_marketing_consent")

        /** Kept on purpose, and counted so that it is visible. Deleting them cannot be undone. */
        val RETAINED = listOf(
            "party_documents" to "party_id = ?1",
            "party_aml_profiles" to "party_id = ?1",
            "party_mandates" to "(principal_party_id = ?1 OR agent_party_id = ?1)",
            "party_statutory_representation_rules" to "principal_party_id = ?1",
            "mcp_native_passkey_age_exception_audit" to "party_id = ?1",
        )
        const val NO_PERIOD = "#15755: no retention period is decided for this dataset in party-service"
    }
}
