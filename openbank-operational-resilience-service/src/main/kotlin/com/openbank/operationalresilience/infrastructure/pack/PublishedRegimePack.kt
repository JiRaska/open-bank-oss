// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.pack

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.governed.ArtifactApproval
import com.openbank.libs.governed.ArtifactSignature
import com.openbank.libs.governed.EffectiveUntil
import com.openbank.libs.governed.EndSemantics
import com.openbank.libs.governed.GovernedArtifact
import com.openbank.libs.governed.Rfc8785HashProfile
import com.openbank.operationalresilience.domain.RegimePack
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant

/** Wire format for new signed artifacts. The canonical envelope includes explicit exclusive instant boundaries. */
data class PublishedRegimePack(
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
    val legalSources: List<String>,
    val owner: String,
)

@ApplicationScoped
class PublishedRegimePackCodec(private val mapper: ObjectMapper, private val parser: RegimePackParser) {
    fun parse(wire: PublishedRegimePack): GovernedArtifact<RegimePack> = GovernedArtifact(
        artifactType = RegimePack.ARTIFACT_TYPE,
        id = wire.id,
        version = wire.version,
        effectiveFrom = wire.effectiveFrom,
        effectiveUntil = wire.effectiveUntil?.let { EffectiveUntil.AtInstant(it, EndSemantics.EXCLUSIVE) },
        contentHash = wire.contentHash,
        hashProfile = Rfc8785HashProfile.ID,
        payload = parser.parse(mapper.writeValueAsBytes(wire.payload)),
        schemaRef = RegimePack.SCHEMA_REF,
        signature = wire.signature,
        approval = wire.approval,
        approvalPolicy = wire.approvalPolicy,
        legalSources = wire.legalSources,
        owner = wire.owner,
    ).also { require(it.id == it.payload.regimeId) }
}
