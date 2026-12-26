// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.vulnintel.infrastructure.persistence

import com.openbank.libs.domain.identifiers.Ids
import com.openbank.vulnintel.application.port.VulnIntelStatePort
import com.openbank.vulnintel.domain.FindingDisposition
import com.openbank.vulnintel.domain.LastRun
import com.openbank.vulnintel.domain.RecordedFinding
import com.openbank.vulnintel.domain.RunOutcome
import com.openbank.vulnintel.domain.VulnFinding
import com.openbank.vulnintel.domain.VulnIntelAudit
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.future.await
import org.hibernate.reactive.mutiny.Mutiny
import java.time.Instant
import java.util.UUID

/**
 * Reactive Hibernate state store: one append-only row per finding per run (the audit trail, and for
 * a visible disposition the triage note itself) and one per run (runs_per_day, counted in the DB so
 * a restart cannot reset it, and how the run ended).
 */
@ApplicationScoped
class PostgresVulnIntelState(private val sf: Mutiny.SessionFactory) : VulnIntelStatePort {

    override suspend fun hasNote(fingerprint: String): Boolean = sf.withSession { s ->
        s.createQuery(
            "SELECT count(f) FROM VulnFindingEntity f WHERE f.fingerprint = :fp AND f.disposition = :recorded",
            java.lang.Long::class.java,
        ).setParameter("fp", fingerprint)
            .setParameter("recorded", FindingDisposition.RECORDED.name)
            .singleResult
    }.map { it.toLong() > 0 }.coAwait()

    override suspend fun recordFinding(finding: VulnFinding, disposition: FindingDisposition, audit: VulnIntelAudit) {
        val e = VulnFindingEntity().apply {
            id = Ids.newId()
            fingerprint = finding.fingerprint
            vulnId = finding.vulnId
            this.disposition = disposition.name
            advisoryUrl = audit.advisoryUrl
            advisorySha256 = finding.advisorySha256
            matchedOn = finding.matchedOn.take(MAX_REASON)
            affectedImages = audit.affectedImages
            noteSummary = finding.note?.summary
            noteMitigation = finding.note?.mitigation
            modelId = audit.modelId
            promptHash = audit.promptHash
            toolCalls = audit.toolCalls.joinToString(",")
            policyDecision = audit.policyDecision.take(MAX_REASON)
            recordedAt = Instant.now()
        }
        sf.withTransaction { s -> s.persist(e) }.coAwait()
    }

    override suspend fun recordedFindings(limit: Int): List<RecordedFinding> = sf.withSession { s ->
        s.createQuery(
            "SELECT f FROM VulnFindingEntity f WHERE f.disposition IN :visible AND f.recordedAt = " +
                "(SELECT max(g.recordedAt) FROM VulnFindingEntity g " +
                "WHERE g.fingerprint = f.fingerprint AND g.disposition IN :visible) " +
                "ORDER BY f.recordedAt DESC, f.vulnId",
            VulnFindingEntity::class.java,
        ).setParameter("visible", FindingDisposition.VISIBLE.map { it.name })
            .setMaxResults(limit).resultList
    }.map { rows -> rows.map(::toRecorded) }.coAwait()

    override suspend fun lastRun(): LastRun? = sf.withSession { s ->
        s.createQuery("SELECT r FROM VulnRunEntity r ORDER BY r.startedAt DESC", VulnRunEntity::class.java)
            .setMaxResults(1).resultList
    }.map { rows ->
        rows.firstOrNull()?.let { r ->
            LastRun(r.startedAt, r.finishedAt, r.outcome?.let(RunOutcome::valueOf), r.reason)
        }
    }.coAwait()

    override suspend fun runsStartedSince(since: Instant): Int = sf.withSession { s ->
        s.createQuery("SELECT count(r) FROM VulnRunEntity r WHERE r.startedAt >= :since", java.lang.Long::class.java)
            .setParameter("since", since).singleResult
    }.map { it.toInt() }.coAwait()

    override suspend fun recordRunStart(at: Instant): UUID {
        val runId = Ids.newId()
        val e = VulnRunEntity().apply {
            id = runId
            startedAt = at
        }
        sf.withTransaction { s -> s.persist(e) }.coAwait()
        return runId
    }

    override suspend fun recordRunEnd(id: UUID, at: Instant, outcome: RunOutcome, reason: String?) {
        sf.withTransaction { s ->
            s.find(VulnRunEntity::class.java, id).invoke { r ->
                r.finishedAt = at
                r.outcome = outcome.name
                r.reason = reason?.take(MAX_REASON)
            }
        }.coAwait()
    }

    override suspend fun lastExamined(vulnIds: Collection<String>): Map<String, Instant> {
        if (vulnIds.isEmpty()) return emptyMap()
        return sf.withSession { s ->
            s.createQuery(
                "SELECT e.vulnId, max(e.examinedAt) FROM VulnExaminationEntity e WHERE e.vulnId IN :ids GROUP BY e.vulnId",
                Array<Any>::class.java,
            ).setParameter("ids", vulnIds.toList()).resultList
        }.map { rows -> rows.associate { it[0] as String to it[1] as Instant } }.coAwait()
    }

    override suspend fun recordExamined(vulnId: String, outcome: String, at: Instant) {
        val e = VulnExaminationEntity().apply {
            id = Ids.newId()
            this.vulnId = vulnId
            this.outcome = outcome
            examinedAt = at
        }
        sf.withTransaction { s -> s.persist(e) }.coAwait()
    }

    private companion object {
        const val MAX_REASON = 255
    }
}

private fun toRecorded(f: VulnFindingEntity) = RecordedFinding(
    vulnId = f.vulnId,
    matchedOn = f.matchedOn,
    advisoryUrl = f.advisoryUrl,
    affectedImages = f.affectedImages.split(',').filter { it.isNotBlank() },
    summary = f.noteSummary,
    mitigation = f.noteMitigation,
    modelId = f.modelId,
    recordedAt = f.recordedAt,
)

private suspend fun <T> Uni<T>.coAwait(): T = subscribeAsCompletionStage().await()
