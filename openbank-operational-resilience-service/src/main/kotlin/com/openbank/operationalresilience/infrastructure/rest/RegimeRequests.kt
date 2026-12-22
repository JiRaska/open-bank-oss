// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.rest

import com.fasterxml.jackson.databind.JsonNode
import com.openbank.libs.governed.ArtifactApproval
import com.openbank.libs.governed.ArtifactSignature
import com.openbank.operationalresilience.domain.EvaluationScope
import com.openbank.operationalresilience.domain.ScopeDimension
import com.openbank.operationalresilience.infrastructure.pack.PublishedRegimePack
import com.openbank.operationalresilience.infrastructure.persistence.SignedRegimeSnapshot
import com.openbank.operationalresilience.infrastructure.persistence.StoredRegimeSnapshot
import com.openbank.operationalresilience.infrastructure.persistence.StoredScopeFact
import java.time.Instant

/** Nullable collection elements model what JSON can actually contain, before domain validation. */
data class PublishRegimePackRequest(
    val id: String,
    val version: Int,
    val effectiveFrom: Instant,
    val effectiveUntil: Instant?,
    val payload: JsonNode,
    val contentHash: String,
    val envelopeHash: String,
    val approval: ArtifactApproval,
    val approvalPolicy: String,
    val signature: ArtifactSignature,
    val legalSources: List<String?>,
    val owner: String,
) {
    fun toPack() = PublishedRegimePack(
        id, version, effectiveFrom, effectiveUntil, payload, contentHash, envelopeHash, approval,
        approvalPolicy, signature,
        legalSources.mapIndexed { index, value -> requireNotNull(value) { "legalSources[$index] is required" } }, owner,
    )
}

data class PublishSnapshotRequest(
    val snapshot: SnapshotRequest,
    val contentHash: String,
    val signature: ArtifactSignature,
) {
    fun toSignedSnapshot() = SignedRegimeSnapshot(snapshot.toSnapshot(), contentHash, signature)
}

data class SnapshotRequest(
    val id: String,
    val scope: EvaluationScope,
    val asOf: Instant,
    val facts: Map<ScopeDimension, StoredScopeFact?>,
    val candidateRegimes: Set<String?>,
) {
    fun toSnapshot() = StoredRegimeSnapshot(
        id,
        scope,
        asOf,
        facts.mapValues { (key, value) -> requireNotNull(value) { "facts[$key] is required" } },
        candidateRegimes.mapIndexed { index, value ->
            requireNotNull(value) { "candidateRegimes[$index] is required" }
        }.toSet(),
    )
}
