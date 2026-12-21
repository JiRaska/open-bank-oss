// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.domain

import com.openbank.libs.governed.ArtifactApproval
import com.openbank.libs.governed.ArtifactSignature
import com.openbank.libs.governed.GovernedArtifact
import com.openbank.libs.governed.SignatureVerdict
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Instant

class RegimeEvaluatorTest {
    private val now = Instant.parse("2030-07-01T00:00:00Z")
    private val scope = EvaluationScope("entity-example", "establishment-example", "arrangement-example")
    private val evaluator = RegimeEvaluator({ _, _ -> SignatureVerdict.VALID })
    private val snapshot = ScopeSnapshot(
        "snapshot-1",
        scope,
        now,
        mapOf(
            ScopeDimension.INSTITUTION_TYPE to ScopeFact.Verified("bank", "evidence-1"),
            ScopeDimension.LICENSE_TYPE to ScopeFact.Verified("foreign-license", "evidence-2"),
        ),
    )

    @Test
    fun `overlapping jurisdictions maintain independent stable outcomes`() {
        val first = activation(pack("synthetic-eu", ScopeDimension.INSTITUTION_TYPE, "bank"))
        val second = activation(pack("synthetic-non-eu", ScopeDimension.LICENSE_TYPE, "foreign-license"))
        val candidates = setOf(first.artifact.id, second.artifact.id)
        val outcomes = evaluator.evaluate(snapshot, candidates, listOf(second, first))
        assertEquals(listOf("synthetic-eu", "synthetic-non-eu"), outcomes.map { it.regimeId })
        assertEquals(List(2) { Applicability.APPLICABLE }, outcomes.map { it.status })
        assertEquals(outcomes, evaluator.evaluate(snapshot, candidates, listOf(first, second)))
        val mismatched = snapshot.copy(
            facts =
            snapshot.facts + (ScopeDimension.LICENSE_TYPE to ScopeFact.Verified("domestic-license", "evidence-3")),
        )
        assertEquals(
            listOf(Applicability.APPLICABLE, Applicability.NOT_APPLICABLE),
            evaluator.evaluate(mismatched, candidates, listOf(first, second)).map { it.status },
        )
    }

    @Test
    fun `signed incompatibility routes two applicable requirements to review independently`() {
        val firstPayload = pack("synthetic-eu", ScopeDimension.INSTITUTION_TYPE, "bank")
        val conflict = firstPayload.requirements.single().copy(conflictsWith = setOf("synthetic-non-eu.review"))
        val first = activation(firstPayload.copy(requirements = listOf(conflict)))
        val second = activation(pack("synthetic-non-eu", ScopeDimension.LICENSE_TYPE, "foreign-license"))
        val outcomes = evaluator.evaluate(snapshot, setOf(first.artifact.id, second.artifact.id), listOf(first, second))
        assertEquals(List(2) { Applicability.APPLICABLE }, outcomes.map { it.status })
        assertEquals(
            listOf(RequirementConflict("synthetic-eu.review", "synthetic-non-eu.review")),
            outcomes.first().requirementConflicts,
        )
        assertEquals(Applicability.REVIEW_REQUIRED, outcomes.first().requirementConflicts.single().status)
    }

    @Test
    fun `missing and conflicting verified facts require review even when another dimension fails`() {
        val payload = pack("synthetic-eu", ScopeDimension.INSTITUTION_TYPE, "other").copy(
            scope = listOf(
                ScopePredicate(ScopeDimension.INSTITUTION_TYPE, setOf("other")),
                ScopePredicate(ScopeDimension.LICENSE_TYPE, setOf("foreign-license")),
            ),
        )
        val activation = activation(payload)
        val missing = snapshot.copy(facts = snapshot.facts - ScopeDimension.LICENSE_TYPE)
        val conflict = snapshot.copy(facts = snapshot.facts + (ScopeDimension.LICENSE_TYPE to ScopeFact.Conflicting))
        val result = evaluate(missing, activation)
        assertEquals(Applicability.REVIEW_REQUIRED, result.status)
        assertEquals(listOf(ScopeDimension.LICENSE_TYPE), result.missingFacts)
        val conflictResult = evaluate(conflict, activation)
        assertEquals(Applicability.REVIEW_REQUIRED, conflictResult.status)
        assertEquals(listOf(ScopeDimension.LICENSE_TYPE), conflictResult.conflictingFacts)
    }

    @Test
    fun `missing expired wrong scope and overlapping activation cannot grant applicability`() {
        val activation = activation(pack("synthetic-eu", ScopeDimension.INSTITUTION_TYPE, "bank"))
        val expired = activation.copy(effectiveUntil = now)
        val wrongScope = activation.copy(scope = scope.copy(entityId = "other-entity"))
        for (invalid in listOf(expired, wrongScope)) {
            assertEquals(ApplicabilityReason.NO_ACTIVATION, evaluate(snapshot, invalid).reason)
        }
        assertEquals(
            ApplicabilityReason.NO_ACTIVATION,
            evaluator.evaluate(snapshot, setOf("synthetic-eu"), emptyList()).single().reason,
        )
        assertEquals(
            ApplicabilityReason.OVERLAPPING_ACTIVATIONS,
            evaluator.evaluate(snapshot, setOf("synthetic-eu"), listOf(activation, activation)).single().reason,
        )
    }

    @Test
    fun `invalid signature and changed content are explicitly refused`() {
        val activation = activation(pack("synthetic-eu", ScopeDimension.INSTITUTION_TYPE, "bank"))
        val rejected = RegimeEvaluator({ _, _ -> SignatureVerdict.INVALID })
            .evaluate(snapshot, setOf("synthetic-eu"), listOf(activation)).single()
        assertEquals(Applicability.REVIEW_REQUIRED, rejected.status)
        assertEquals("governed.signature_invalid", rejected.artifactRefusalCode)
        val tampered = activation.copy(
            artifact = activation.artifact.copy(
                payload = activation.artifact.payload.copy(
                    scope = listOf(ScopePredicate(ScopeDimension.INSTITUTION_TYPE, setOf("other"))),
                ),
            ),
        )
        assertEquals("governed.content_hash_mismatch", evaluate(snapshot, tampered).artifactRefusalCode)
    }

    @Test
    fun `historical replay uses pinned version across activation change`() {
        val first = activation(pack("synthetic-eu", ScopeDimension.INSTITUTION_TYPE, "bank"))
        val second = activation(pack("synthetic-eu", ScopeDimension.INSTITUTION_TYPE, "other"), version = 2)
        val later = now.plusSeconds(60)
        val active = listOf(first.copy(effectiveUntil = later), second.copy(effectiveFrom = later))
        val before = evaluator.evaluate(snapshot, setOf("synthetic-eu"), active).single()
        val after = evaluator.evaluate(snapshot.copy(asOf = later), setOf("synthetic-eu"), active).single()
        assertEquals(Applicability.APPLICABLE, before.status)
        assertEquals(1, before.pack?.version)
        assertEquals(Applicability.NOT_APPLICABLE, after.status)
        assertEquals(2, after.pack?.version)
    }

    @Test
    fun `unqualified requirement or absent source is rejected`() {
        val valid = pack("synthetic-eu", ScopeDimension.INSTITUTION_TYPE, "bank")
        assertThrows(IllegalArgumentException::class.java) {
            valid.copy(requirements = listOf(valid.requirements.single().copy(id = "other.review")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            valid.copy(requirements = listOf(valid.requirements.single().copy(sourceRevisionIds = setOf("missing"))))
        }
    }

    private fun evaluate(snapshot: ScopeSnapshot, activation: RegimeActivation): RegimeOutcome =
        evaluator.evaluate(snapshot, setOf(activation.artifact.id), listOf(activation)).single()

    private fun pack(id: String, dimension: ScopeDimension, value: String): RegimePack = RegimePack(
        id,
        "synthetic-authority",
        ProfileKind.NATIONAL,
        listOf(ScopePredicate(dimension, setOf(value))),
        listOf(SourceRevision("source-1", "synthetic-authority", "v1", "synthetic fixture")),
        listOf(RegimeRequirement("$id.review", ObligationNature.LAW, setOf("source-1"), setOf("control-1"))),
    )

    private fun activation(payload: RegimePack, version: Int = 1): RegimeActivation {
        val start = now.minusSeconds(60)
        val artifact = GovernedArtifact.seal(RegimePack.ARTIFACT_TYPE, payload.regimeId, version, start, payload).copy(
            schemaRef = RegimePack.SCHEMA_REF,
            approvalPolicy = "test-policy",
            approval = ArtifactApproval("test-policy", "maker", "checker", start),
            signature = ArtifactSignature("test-key", "test-algorithm", "test-signature"),
        )
        return RegimeActivation(scope, artifact, artifact.envelopeHash(), start, null, "approval-example")
    }
}
