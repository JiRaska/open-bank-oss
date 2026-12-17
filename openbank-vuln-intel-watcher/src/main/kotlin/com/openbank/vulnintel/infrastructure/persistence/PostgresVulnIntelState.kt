// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.vulnintel.infrastructure.persistence

import com.openbank.libs.domain.identifiers.Ids
import com.openbank.vulnintel.application.port.VulnIntelStatePort
import com.openbank.vulnintel.domain.FindingDisposition
import com.openbank.vulnintel.domain.VulnFinding
import com.openbank.vulnintel.domain.VulnIntelAudit
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.future.await
import org.hibernate.reactive.mutiny.Mutiny
import java.time.Instant

/**
 * Reactive Hibernate state store: one append-only row per finding per run (the audit trail) and
 * one per run start (runs_per_day, counted in the DB so a restart cannot reset it). Dedup reads
 * the latest row of a fingerprint that carries an issue URL — a FILED, COMMENTED or DUPLICATE —
 * so a CVE is handed to GitHub at most once, closed issue or not.
 */
@ApplicationScoped
class PostgresVulnIntelState(private val sf: Mutiny.SessionFactory) : VulnIntelStatePort {

    override suspend fun issueFor(fingerprint: String): String? = sf.withSession { s ->
        s.createQuery(
            "SELECT f.issueUrl FROM VulnFindingEntity f WHERE f.fingerprint = :fp AND f.issueUrl IS NOT NULL " +
                "AND f.disposition IN :terminal ORDER BY f.recordedAt DESC",
            String::class.java,
        ).setParameter("fp", fingerprint)
            .setParameter("terminal", FindingDisposition.TERMINAL_SUCCESSES.map { it.name })
            .setMaxResults(1).resultList
    }.map { it.firstOrNull() }.coAwait()

    override suspend fun recordFinding(
        finding: VulnFinding,
        disposition: FindingDisposition,
        issueUrl: String?,
        audit: VulnIntelAudit,
    ) {
        val e = VulnFindingEntity().apply {
            id = Ids.newId()
            fingerprint = finding.fingerprint
            vulnId = finding.vulnId
            this.disposition = disposition.name
            this.issueUrl = issueUrl
            advisoryUrl = audit.advisoryUrl
            advisorySha256 = finding.advisorySha256
            matchedOn = finding.matchedOn.take(MAX_REASON)
            affectedImages = audit.affectedImages
            modelId = audit.modelId
            promptHash = audit.promptHash
            toolCalls = audit.toolCalls.joinToString(",")
            policyDecision = audit.policyDecision.take(MAX_REASON)
            recordedAt = Instant.now()
        }
        sf.withTransaction { s -> s.persist(e) }.coAwait()
    }

    override suspend fun runsStartedSince(since: Instant): Int = sf.withSession { s ->
        s.createQuery("SELECT count(r) FROM VulnRunEntity r WHERE r.startedAt >= :since", java.lang.Long::class.java)
            .setParameter("since", since).singleResult
    }.map { it.toInt() }.coAwait()

    override suspend fun recordRunStart(at: Instant) {
        val e = VulnRunEntity().apply {
            id = Ids.newId()
            startedAt = at
        }
        sf.withTransaction { s -> s.persist(e) }.coAwait()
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

    private suspend fun <T> Uni<T>.coAwait(): T = subscribeAsCompletionStage().await()

    private companion object {
        const val MAX_REASON = 255
    }
}
