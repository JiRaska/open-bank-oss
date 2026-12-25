// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.gdpr.ErasureAction
import com.openbank.libs.gdpr.ErasureReport
import com.openbank.libs.gdpr.ErasureReportJson
import com.openbank.party.domain.model.PartyErasureStatus
import com.openbank.party.infrastructure.persistence.entity.PartyErasureOutcomeEntity
import com.openbank.party.infrastructure.persistence.entity.PartyErasureRequestEntity
import io.smallrye.mutiny.Uni
import org.hibernate.reactive.mutiny.Mutiny
import java.time.Instant
import java.util.UUID

/** What was asked for one erasure and what each service answered. Runs in the caller's session. */
internal class PartyErasureRecords(private val session: Mutiny.Session, private val objectMapper: ObjectMapper) {
    fun saveRequest(id: UUID, erasedAt: Instant, expected: Set<String>): Uni<Int> = session.createNativeQuery<Any>(
        "INSERT INTO party_erasure_requests (party_id, erased_at, expected_services) VALUES (?1, ?2, ?3) " +
            "ON CONFLICT (party_id) DO UPDATE SET erased_at = excluded.erased_at, " +
            "expected_services = excluded.expected_services",
    ).setParameter(1, id).setParameter(2, erasedAt).setParameter(EXPECTED, expected.sorted().joinToString(","))
        .executeUpdate()

    /**
     * Whether [report] can be an answer: its party is erased, and not later than the last erasure on record.
     * A party erased before requests were recorded has none. The second covers the rounding of the column.
     */
    fun isAnswerable(report: ErasureReport): Uni<Boolean> = session.createNativeQuery(
        "SELECT count(*) FROM parties p LEFT JOIN party_erasure_requests r ON r.party_id = p.party_id " +
            "WHERE p.party_id = ?1 AND p.status = 'CLOSED' AND (r.party_id IS NULL OR r.erased_at >= ?2)",
        java.lang.Long::class.java,
    ).setParameter(1, report.partyId).setParameter(2, report.erasedAt.minusSeconds(1)).singleResult
        .map { it.toLong() > 0 }

    /** The first answer to an erasure stays. A repeated one finds nothing left and would hide what was erased. */
    fun saveReport(report: ErasureReport): Uni<Int> = session.createNativeQuery<Any>(
        "INSERT INTO party_erasure_outcomes " +
            "(party_id, service, erased_at, reported_at, pending_decision, items) " +
            "VALUES (?1, ?2, ?3, ?4, ?5, ?6) ON CONFLICT (party_id, service, erased_at) DO NOTHING",
    ).setParameter(PARTY, report.partyId).setParameter(SERVICE, report.service).setParameter(ERASED_AT, report.erasedAt)
        .setParameter(REPORTED_AT, report.reportedAt)
        .setParameter(PENDING, report.items.any { it.action == ErasureAction.RETAINED_PENDING_DECISION })
        .setParameter(ITEMS, ErasureReportJson.write(objectMapper, report))
        .executeUpdate()

    fun status(partyId: UUID): Uni<PartyErasureStatus?> =
        session.find(PartyErasureRequestEntity::class.java, partyId).flatMap { request ->
            if (request == null) {
                Uni.createFrom().nullItem()
            } else {
                outcomes(partyId).map { request.toStatus(it) }
            }
        }

    private fun outcomes(id: UUID): Uni<List<PartyErasureOutcomeEntity>> = session.createQuery(
        "from PartyErasureOutcomeEntity where partyId = ?1 order by erasedAt desc, service",
        PartyErasureOutcomeEntity::class.java,
    ).setParameter(1, id).resultList

    private fun PartyErasureRequestEntity.toStatus(rows: List<PartyErasureOutcomeEntity>): PartyErasureStatus {
        val (current, earlier) = rows.partition { it.erasedAt >= erasedAt }
        return PartyErasureStatus(
            partyId = partyId,
            erasedAt = erasedAt,
            reports = current.map { ErasureReportJson.read(objectMapper, it.items) },
            earlierReports = earlier.map { ErasureReportJson.read(objectMapper, it.items) },
            missing = expectedServices.split(',').filter { it.isNotEmpty() } - current.map { it.service }.toSet(),
        )
    }

    private companion object {
        const val PARTY = 1
        const val SERVICE = 2
        const val ERASED_AT = 3
        const val REPORTED_AT = 4
        const val PENDING = 5
        const val ITEMS = 6
        const val EXPECTED = 3
    }
}
