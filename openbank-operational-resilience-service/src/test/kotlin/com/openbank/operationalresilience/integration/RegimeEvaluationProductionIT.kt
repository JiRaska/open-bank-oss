// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.governance.StaffIdentity
import com.openbank.libs.governed.ArtifactApproval
import com.openbank.libs.governed.ArtifactSignature
import com.openbank.libs.governed.GovernedArtifact
import com.openbank.libs.governed.Rfc8785HashProfile
import com.openbank.operationalresilience.application.RegimeEvaluationAuthorization
import com.openbank.operationalresilience.application.RegimeEvaluationService
import com.openbank.operationalresilience.domain.Applicability
import com.openbank.operationalresilience.domain.ApplicabilityReason
import com.openbank.operationalresilience.domain.EvaluationScope
import com.openbank.operationalresilience.domain.ObligationNature
import com.openbank.operationalresilience.domain.ProfileKind
import com.openbank.operationalresilience.domain.RegimeActivationIntent
import com.openbank.operationalresilience.domain.RegimeEvaluator
import com.openbank.operationalresilience.domain.RegimePack
import com.openbank.operationalresilience.domain.RegimeRequirement
import com.openbank.operationalresilience.domain.ScopeDimension
import com.openbank.operationalresilience.domain.ScopePredicate
import com.openbank.operationalresilience.domain.SourceRevision
import com.openbank.operationalresilience.infrastructure.pack.PublishedRegimePack
import com.openbank.operationalresilience.infrastructure.pack.RegimeSignatureVerifier
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimeActivationStore
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimeEvaluationSource
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimeEvaluationStore
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimePackStore
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimeSnapshotStore
import com.openbank.operationalresilience.infrastructure.persistence.SignedRegimeSnapshot
import com.openbank.operationalresilience.infrastructure.persistence.StoredFactState
import com.openbank.operationalresilience.infrastructure.persistence.StoredRegimeSnapshot
import com.openbank.operationalresilience.infrastructure.persistence.StoredScopeFact
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.inject.Inject
import kotlinx.coroutines.runBlocking
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(RegimePostgresTestResource::class, restrictToAnnotatedClass = true)
class RegimeEvaluationProductionIT {
    @Inject
    lateinit var packs: PgRegimePackStore

    @Inject
    lateinit var activations: PgRegimeActivationStore

    @Inject
    lateinit var snapshotsStore: PgRegimeSnapshotStore

    @Inject
    lateinit var source: PgRegimeEvaluationSource

    @Inject
    lateinit var evaluations: PgRegimeEvaluationStore

    @Inject
    lateinit var verifier: RegimeSignatureVerifier

    @Inject
    lateinit var pool: PgPool

    @Inject
    lateinit var mapper: ObjectMapper

    @ConfigProperty(name = "test.regime-signing.private-key")
    lateinit var privateKey: String

    @ConfigProperty(name = "test.snapshot-signing.private-key")
    lateinit var sourcePrivateKey: String

    private val maker = StaffIdentity("maker", "person-maker", true)
    private val checker = StaffIdentity("checker", "person-checker", true)

    @Test
    fun `golden fixture cases evaluate on the production source and evaluator`(): Unit = runBlocking {
        val fixture = mapper.readTree(Files.readAllBytes(fixturePath()))
        val profiles = fixture.get("profiles").associate { it.get("regimeId").asText() to it }
        fixture.get("cases").forEach { caseNode ->
            val scope = EvaluationScope(
                "entity-${UUID.randomUUID()}",
                "establishment-1",
                "arrangement-1",
            )
            seedEntityGrant(pool, requireNotNull(maker.person), scope.entityId)
            seedEntityGrant(pool, requireNotNull(checker.person), scope.entityId)
            val asOf = Instant.parse(caseNode.get("asOf").asText())
            val caseId = caseNode.get("id").asText()
            val published = mutableMapOf<String, PublishedRegimePack>()
            caseNode.get("activationStates").fields().forEach { (regimeId, stateNode) ->
                val state = stateNode.asText()
                if (state != "missing") {
                    val pack = signed(profiles.getValue(regimeId), caseId == "incompatible-requirements")
                    packs.publish(pack, scope, maker)
                    published[regimeId] = pack
                    activateState(scope, pack, state, asOf)
                }
            }
            val snapshot = publishSnapshot(
                scope,
                "case-$caseId",
                asOf,
                caseNode.get("facts"),
                setOf("synthetic-eu", "synthetic-non-eu"),
            )
            val outcomes = RegimeEvaluator(verifier).evaluate(
                snapshot,
                source.candidateRegimes(snapshot),
                source.activations(snapshot),
            ).associateBy { it.regimeId }
            caseNode.get("expectedOutcomes").fields().forEach { (regimeId, expected) ->
                assertEquals(
                    Applicability.valueOf(expected.asText()),
                    outcomes.getValue(regimeId).status,
                    "${caseNode.get("id").asText()} $regimeId",
                )
            }
            if (caseNode.get("id").asText() == "conflicting-activation") {
                assertEquals(ApplicabilityReason.OVERLAPPING_ACTIVATIONS, outcomes.getValue("synthetic-non-eu").reason)
            }
        }
    }

    @Test
    fun `overlapping stored activations stay review required instead of last write wins`(): Unit = runBlocking {
        val scope = EvaluationScope("entity-${UUID.randomUUID()}", "establishment-1", "arrangement-1")
        seedEntityGrant(pool, requireNotNull(maker.person), scope.entityId)
        seedEntityGrant(pool, requireNotNull(checker.person), scope.entityId)
        val pack = signed(minimalProfile("synthetic-overlap"), conflict = false)
        packs.publish(pack, scope, maker)
        val start = Instant.now().plusSeconds(3_600).truncatedTo(ChronoUnit.SECONDS)
        execute(scope, pack, 0, start, null)
        insertOverlappingActivation(scope, pack, start, start.plusSeconds(30))
        val snapshot = publishSnapshot(
            scope,
            "overlap-snapshot",
            start.plusSeconds(60),
            mapper.readTree("""{"institutionTypes":"bank"}"""),
            setOf("synthetic-overlap"),
        )
        val service = RegimeEvaluationService(
            object : RegimeEvaluationAuthorization {
                override suspend fun requireEvaluate(scope: EvaluationScope) = maker
                override suspend fun requireRead(scope: EvaluationScope) = Unit
            },
            source,
            evaluations,
            RegimeEvaluator(verifier),
        )
        val recorded = service.evaluate(scope, snapshot.id)
        val outcome = recorded.outcomes.single()
        assertEquals(Applicability.REVIEW_REQUIRED, outcome.status)
        assertEquals(ApplicabilityReason.OVERLAPPING_ACTIVATIONS, outcome.reason)
        assertTrue(source.activations(snapshot).size >= 2)
    }

    private suspend fun activateState(
        scope: EvaluationScope,
        pack: PublishedRegimePack,
        state: String,
        asOf: Instant,
    ) {
        val start = Instant.now().plusSeconds(3_600).truncatedTo(ChronoUnit.SECONDS)
        when (state) {
            "active" -> execute(scope, pack, 0, start, null)
            "inactive" -> execute(scope, pack, 0, asOf.plusSeconds(86_400), null)
            "expired" -> execute(scope, pack, 0, start, asOf.minusSeconds(1))
            "unverified" -> {
                execute(scope, pack, 0, start, null)
                tamperStoredSignature(scope, pack)
            }
            "ambiguous" -> {
                execute(scope, pack, 0, start, null)
                insertOverlappingActivation(scope, pack, start, start.plusSeconds(30))
            }
            else -> error("unknown activation state $state")
        }
    }

    private suspend fun execute(
        scope: EvaluationScope,
        pack: PublishedRegimePack,
        revision: Long,
        at: Instant,
        until: Instant?,
    ) {
        val intent = RegimeActivationIntent(
            scope,
            pack.id,
            pack.version,
            pack.envelopeHash,
            revision,
            at,
            until,
            "synthetic approval",
        )
        val proposed = activations.propose(intent, "act-$revision-${pack.id}", maker)
        val id = UUID.fromString(proposed.proposal.id)
        activations.approve(scope, pack.id, id, 1, checker)
        activations.activate(scope, pack.id, id, 2, maker)
    }

    private suspend fun insertOverlappingActivation(
        scope: EvaluationScope,
        pack: PublishedRegimePack,
        firstStart: Instant,
        secondStart: Instant,
    ) {
        pool.preparedQuery(
            """
            INSERT INTO resilience_regime_activations
                (id,entity_id,establishment_id,arrangement_id,regime_id,version,envelope_hash,scope_revision,
                effective_from,effective_until,approval_ref,activated_by,recorded_at)
            VALUES ($1,$2,$3,$4,$5,$6,$7,2,$8,NULL,'overlap-approval','synthetic-overlap',now())
            """.trimIndent(),
        ).execute(
            Tuple.tuple().addUUID(UUID.randomUUID()).addString(scope.entityId).addString(scope.establishmentId)
                .addString(scope.arrangementId).addString(pack.id).addInteger(pack.version)
                .addString(pack.envelopeHash).addOffsetDateTime(secondStart.atOffset(java.time.ZoneOffset.UTC)),
        ).awaitSuspending()
        check(firstStart < secondStart)
    }

    private suspend fun tamperStoredSignature(scope: EvaluationScope, pack: PublishedRegimePack) {
        val tampered = pack.copy(signature = pack.signature.copy(value = pack.signature.value.reversed()))
        pool.preparedQuery(
            """
            UPDATE resilience_regime_packs SET artifact_json=$1
            WHERE entity_id=$2 AND establishment_id=$3 AND arrangement_id=$4 AND regime_id=$5 AND version=$6
            """.trimIndent(),
        ).execute(
            Tuple.of(
                mapper.writeValueAsString(tampered),
                scope.entityId,
                scope.establishmentId,
                scope.arrangementId,
                pack.id,
                pack.version,
            ),
        ).awaitSuspending()
    }

    private suspend fun publishSnapshot(
        scope: EvaluationScope,
        id: String,
        asOf: Instant,
        facts: JsonNode,
        candidates: Set<String>,
    ) = run {
        val storedFacts = DIMENSIONS.mapNotNull { (fixtureKey, dimension) ->
            if (!facts.has(fixtureKey)) return@mapNotNull null
            val value = facts.get(fixtureKey)
            val stored = when {
                value == null || value.isNull -> StoredScopeFact(StoredFactState.UNKNOWN)
                value.isObject && value.has("conflicting") -> StoredScopeFact(StoredFactState.CONFLICTING)
                else -> StoredScopeFact(StoredFactState.VERIFIED, value.asText(), "synthetic-evidence")
            }
            dimension to stored
        }.toMap()
        val snapshot = StoredRegimeSnapshot(id, scope, asOf, storedFacts, candidates)
        val hash = Rfc8785HashProfile.hash { snapshot.canonicalValue() }
        val signature = sign(hash, "source-key", sourcePrivateKey, PgRegimeSnapshotStore.SIGNING_PROFILE)
        snapshotsStore.publish(scope, SignedRegimeSnapshot(snapshot, hash, signature), maker)
        requireNotNull(source.findSnapshot(scope, id))
    }

    private fun signed(profile: JsonNode, conflict: Boolean): PublishedRegimePack {
        val at = Instant.parse("2020-01-01T00:00:00Z")
        val payload = toPack(profile, conflict)
        val approval = ArtifactApproval("synthetic-policy", "publisher", "reviewer", at)
        val artifact = GovernedArtifact.seal(RegimePack.ARTIFACT_TYPE, payload.regimeId, 1, at, payload).copy(
            schemaRef = RegimePack.SCHEMA_REF,
            approval = approval,
            approvalPolicy = approval.policyRef,
            legalSources = payload.sources.map { it.id },
            owner = "synthetic-owner",
        )
        val digest = artifact.envelopeHash()
        val signature = sign(digest, "test-key", privateKey, ArtifactSignature.SIGNING_INPUT_ENVELOPE_HASH_V1)
        return PublishedRegimePack(
            payload.regimeId, 1, at, null, mapper.valueToTree(payload.canonicalValue()), artifact.contentHash, digest,
            approval, approval.policyRef, signature, artifact.legalSources, "synthetic-owner",
        )
    }

    private fun toPack(profile: JsonNode, conflict: Boolean): RegimePack {
        val regimeId = profile.get("regimeId").asText()
        val scope = DIMENSIONS.mapNotNull { (fixtureKey, dimension) ->
            val values = profile.path("scope").path(fixtureKey)
            if (!values.isArray || values.isEmpty) {
                null
            } else {
                ScopePredicate(dimension, values.map { it.asText() }.toSet())
            }
        }
        val requirements = profile.get("requirements").map { requirement ->
            val sources = requirement.get("sourceRevisionIds").map { it.asText() }.toSet()
            val conflicts = if (conflict && requirement.get("requirementId").asText() == "synthetic-eu.review") {
                setOf("synthetic-non-eu.review")
            } else {
                emptySet()
            }
            RegimeRequirement(
                requirement.get("requirementId").asText(),
                nature(requirement.get("obligationNature").asText()),
                sources,
                setOf("control-1"),
                conflicts,
            )
        }
        val sourceIds = requirements.flatMap { it.sourceRevisionIds }.toSet()
        return RegimePack(
            regimeId,
            "synthetic-authority",
            if (profile.get("profileKind").asText() ==
                "supranational"
            ) {
                ProfileKind.SUPRANATIONAL
            } else {
                ProfileKind.NATIONAL
            },
            scope,
            sourceIds.map { SourceRevision(it, "synthetic-authority", "v1", "synthetic fixture") },
            requirements,
        )
    }

    private fun nature(value: String): ObligationNature = when (value) {
        "law" -> ObligationNature.LAW
        "supervisory-guidance" -> ObligationNature.SUPERVISORY_GUIDANCE
        else -> ObligationNature.VOLUNTARY_POLICY
    }

    private fun minimalProfile(id: String): JsonNode = mapper.readTree(
        """
        {"regimeId":"$id","profileKind":"national","scope":{"institutionTypes":["bank"]},
         "requirements":[{"requirementId":"$id.review","obligationNature":"law","sourceRevisionIds":["src"]}]}
        """.trimIndent(),
    )

    private fun fixturePath(): Path {
        val candidates = listOf(
            Path.of("docs/design/fixtures/operational-resilience/regime-evaluation.json"),
            Path.of("../docs/design/fixtures/operational-resilience/regime-evaluation.json"),
            Path.of("../../docs/design/fixtures/operational-resilience/regime-evaluation.json"),
        )
        return candidates.firstOrNull { Files.isRegularFile(it) }
            ?: error("golden fixture regime-evaluation.json not found")
    }

    private fun sign(hash: String, keyId: String, encoded: String, profile: String): ArtifactSignature {
        val key = KeyFactory.getInstance("Ed25519")
            .generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(encoded)))
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(key)
        signer.update(hash.toByteArray(Charsets.UTF_8))
        return ArtifactSignature(keyId, "Ed25519", Base64.getEncoder().encodeToString(signer.sign()), profile)
    }

    private companion object {
        val DIMENSIONS = mapOf(
            "institutionTypes" to ScopeDimension.INSTITUTION_TYPE,
            "licenseTypes" to ScopeDimension.LICENSE_TYPE,
            "establishmentJurisdictions" to ScopeDimension.ESTABLISHMENT_JURISDICTION,
            "arrangementKinds" to ScopeDimension.ARRANGEMENT_KIND,
        )
    }
}
