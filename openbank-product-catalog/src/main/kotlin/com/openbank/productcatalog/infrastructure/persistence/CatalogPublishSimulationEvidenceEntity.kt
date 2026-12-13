// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.persistence

import com.openbank.productcatalog.application.CatalogConflictException
import com.openbank.productcatalog.application.PublishSimulationEvidence
import com.openbank.productcatalog.application.PublishSimulationStaleException
import com.openbank.productcatalog.application.PublishSimulationVerdict
import com.openbank.productcatalog.application.SimulationAcknowledgement
import io.smallrye.mutiny.Uni
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.reactive.mutiny.Mutiny
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** ADR-0352 §11.4 publish simulation evidence (V26). Append-only: written once, in the publishing transaction. */
@Entity
@Table(name = "catalog_publish_simulation_evidence")
class CatalogPublishSimulationEvidenceEntity {
    @Id
    @Column(name = "id")
    lateinit var id: UUID

    @Column(name = "revision_id")
    lateinit var revisionId: UUID

    @Column(name = "offering_id")
    lateinit var offeringId: UUID

    @Column(name = "kind")
    lateinit var kind: String

    @Column(name = "candidate_hash")
    lateinit var candidateHash: String

    @Column(name = "baseline_revision_id")
    var baselineRevisionId: UUID? = null

    @Column(name = "baseline_hash")
    var baselineHash: String? = null

    @Column(name = "valid")
    var valid: Boolean = false

    @Column(name = "identical")
    var identical: Boolean = false

    @Column(name = "changed_accounts")
    var changedAccounts: Int = 0

    @Column(name = "threshold_crossed")
    var thresholdCrossed: Int = 0

    @Column(name = "materiality_threshold")
    lateinit var materialityThreshold: BigDecimal

    @Column(name = "portfolio_seed")
    var portfolioSeed: Long = 0

    @Column(name = "portfolio_size")
    var portfolioSize: Int = 0

    @Column(name = "range_from")
    lateinit var rangeFrom: LocalDate

    @Column(name = "range_to")
    lateinit var rangeTo: LocalDate

    @Column(name = "diff_sha256")
    lateinit var diffSha256: String

    @Column(name = "acknowledgement_required")
    var acknowledgementRequired: Boolean = false

    @Column(name = "acknowledged_by")
    var acknowledgedBy: String? = null

    @Column(name = "acknowledgement_reason")
    var acknowledgementReason: String? = null

    @Column(name = "recorded_at")
    lateinit var recordedAt: Instant
}

internal fun PublishSimulationEvidence.toEntity() = CatalogPublishSimulationEvidenceEntity().also { e ->
    e.id = id
    e.revisionId = revisionId
    e.offeringId = verdict.offeringId
    e.kind = verdict.kind
    e.candidateHash = verdict.candidateHash
    e.baselineRevisionId = verdict.baselineRevisionId
    e.baselineHash = verdict.baselineHash
    e.valid = verdict.valid
    e.identical = verdict.identical
    e.changedAccounts = verdict.changedAccounts
    e.thresholdCrossed = verdict.thresholdCrossed
    e.materialityThreshold = verdict.materialityThreshold
    e.portfolioSeed = verdict.portfolioSeed
    e.portfolioSize = verdict.portfolioSize
    e.rangeFrom = verdict.rangeFrom
    e.rangeTo = verdict.rangeTo
    e.diffSha256 = verdict.diffSha256
    e.acknowledgementRequired = verdict.acknowledgementRequired
    e.acknowledgedBy = acknowledgement?.actorId
    e.acknowledgementReason = acknowledgement?.reason
    e.recordedAt = recordedAt
}

internal fun CatalogPublishSimulationEvidenceEntity.toDomain() = PublishSimulationEvidence(
    id = id,
    revisionId = revisionId,
    verdict = PublishSimulationVerdict(
        offeringId = offeringId,
        kind = kind,
        candidateHash = candidateHash.trim(),
        baselineRevisionId = baselineRevisionId,
        baselineHash = baselineHash?.trim(),
        valid = valid,
        identical = identical,
        changedAccounts = changedAccounts,
        thresholdCrossed = thresholdCrossed,
        materialityThreshold = materialityThreshold,
        portfolioSeed = portfolioSeed,
        portfolioSize = portfolioSize,
        rangeFrom = rangeFrom,
        rangeTo = rangeTo,
        diffSha256 = diffSha256.trim(),
        acknowledgementRequired = acknowledgementRequired,
    ),
    acknowledgement = acknowledgedBy?.let { SimulationAcknowledgement(it, acknowledgementReason.orEmpty()) },
    recordedAt = recordedAt,
)

/** The evidence of [revisionId]'s publication, or null. */
internal fun Mutiny.Session.findSimulationEvidence(revisionId: UUID): Uni<PublishSimulationEvidence?> = createQuery(
    "FROM CatalogPublishSimulationEvidenceEntity WHERE revisionId = :revisionId",
    CatalogPublishSimulationEvidenceEntity::class.java,
).setParameter("revisionId", revisionId).resultList.map { rows -> rows.firstOrNull()?.toDomain() }

/** Records the verdict in the publishing transaction. A fresh id per publication: merge, never persist. */
internal fun Mutiny.Session.recordSimulationEvidence(simulation: PublishSimulationEvidence?): Uni<Void> =
    if (simulation == null) Uni.createFrom().voidItem() else merge(simulation.toEntity()).replaceWithVoid()

/**
 * ADR-0352 §11.4: the verdict binds to the baseline effective at the draft's start ([at] is the draft's
 * `effectiveFrom`, else the publication instant): the revision the publication supersedes. Read again under
 * the offering lock, so a revision published, scheduled or retired in between makes the evidence stale.
 */
internal fun Mutiny.Session.requireCurrentBaseline(
    offeringId: UUID,
    at: Instant,
    simulation: PublishSimulationEvidence?,
): Uni<Void> = if (simulation == null) {
    Uni.createFrom().voidItem()
} else {
    createQuery(
        """FROM CatalogRevisionEntity r WHERE r.offeringId = :offeringId """ +
            """AND r.state IN ('PUBLISHED', 'SUPERSEDED') """ +
            """AND (r.effectiveFrom IS NULL OR r.effectiveFrom <= :at) """ +
            """AND (r.effectiveTo IS NULL OR r.effectiveTo > :at) ORDER BY r.number DESC, r.id""",
        CatalogRevisionEntity::class.java,
    ).setParameter("offeringId", offeringId).setParameter("at", at).setMaxResults(1).resultList.map { rows ->
        if (rows.firstOrNull()?.id != simulation.verdict.baselineRevisionId) throw PublishSimulationStaleException()
    }.replaceWithVoid()
}

/**
 * Defence in depth for the ADR-0352 §11.4 gate: whatever path reaches this port, an IR-bearing
 * revision is never published without the simulation evidence of that same revision, and a
 * revision without IR never carries any. The service layer already guarantees both; this makes
 * the guarantee hold for any future caller of the port too.
 */
internal fun requireSimulationEvidence(draft: CatalogRevisionEntity, simulation: PublishSimulationEvidence?) {
    val carriesIr = draft.content.getValue("behaviour") != null
    if (carriesIr && simulation == null) {
        throw CatalogConflictException("revision carries product IR; it publishes only with simulation evidence")
    }
    if (simulation != null && (!carriesIr || simulation.revisionId != draft.id)) {
        throw CatalogConflictException("simulation evidence does not belong to this revision")
    }
}
