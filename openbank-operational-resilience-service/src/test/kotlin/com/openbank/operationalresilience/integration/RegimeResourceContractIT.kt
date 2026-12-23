// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.authz.AuthzDecision
import com.openbank.libs.authz.PolicyDecisionPoint
import com.openbank.libs.governance.StaffIdentity
import com.openbank.libs.governed.ArtifactApproval
import com.openbank.libs.governed.ArtifactSignature
import com.openbank.libs.governed.GovernedArtifact
import com.openbank.libs.governed.Rfc8785HashProfile
import com.openbank.libs.testing.openapi.OpenApiWireValidator
import com.openbank.operationalresilience.application.RecordedRegimeEvaluation
import com.openbank.operationalresilience.domain.EvaluationScope
import com.openbank.operationalresilience.domain.ObligationNature
import com.openbank.operationalresilience.domain.ProfileKind
import com.openbank.operationalresilience.domain.RegimeActivationIntent
import com.openbank.operationalresilience.domain.RegimePack
import com.openbank.operationalresilience.domain.RegimeRequirement
import com.openbank.operationalresilience.domain.ScopeDimension
import com.openbank.operationalresilience.domain.ScopePredicate
import com.openbank.operationalresilience.domain.SourceRevision
import com.openbank.operationalresilience.infrastructure.pack.PublishedRegimePack
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimeActivationStore
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimeEvaluationStore
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimePackStore
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimeSnapshotStore
import com.openbank.operationalresilience.infrastructure.persistence.SignedRegimeSnapshot
import com.openbank.operationalresilience.infrastructure.persistence.StoredFactState
import com.openbank.operationalresilience.infrastructure.persistence.StoredRegimeSnapshot
import com.openbank.operationalresilience.infrastructure.persistence.StoredScopeFact
import io.mockk.coEvery
import io.mockk.mockk
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.inject.Inject
import kotlinx.coroutines.runBlocking
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(RegimePostgresTestResource::class, restrictToAnnotatedClass = true)
class RegimeResourceContractIT {
    @Inject
    lateinit var evaluations: PgRegimeEvaluationStore

    @Inject
    lateinit var packs: PgRegimePackStore

    @Inject
    lateinit var activations: PgRegimeActivationStore

    @Inject
    lateinit var snapshots: PgRegimeSnapshotStore

    @Inject
    lateinit var mapper: ObjectMapper

    @Inject
    lateinit var pool: PgPool

    @ConfigProperty(name = "test.regime-signing.private-key")
    lateinit var privateKey: String

    @ConfigProperty(name = "test.snapshot-signing.private-key")
    lateinit var sourcePrivateKey: String

    @BeforeEach
    fun policy() {
        val pdp = mockk<PolicyDecisionPoint>()
        coEvery { pdp.allow(any()) } answers {
            val query = firstArg<com.openbank.libs.authz.AuthzQuery>()
            AuthzDecision(
                allow = query.principal.attributes["person_id"] == "synthetic-staff" &&
                    query.resource?.type == "operationalResilienceEntity" &&
                    query.resource?.id == "allowed-entity" &&
                    query.action in setOf(
                        "operationalResilienceRegime.read",
                        "operationalResilienceRegime.publish",
                        "operationalResilienceRegime.evaluate",
                        "operationalResilienceRegime.propose",
                        "operationalResilienceRegime.approve",
                        "operationalResilienceRegime.activate",
                    ),
            )
        }
        QuarkusMock.installMockForType(pdp, PolicyDecisionPoint::class.java)
    }

    @Test
    fun `anonymous HTTP route is authenticated`() {
        given().get(
            "$BASE/allowed-entity/establishments/establishment-1/arrangements/arrangement-1/regime-evaluations/${UUID.randomUUID()}",
        )
            .then().statusCode(401)
    }

    @Test
    @TestSecurity(user = "synthetic-staff", roles = ["ROLE_COMPLIANCE"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "synthetic-subject"),
            Claim(
                key = "preferred_username",
                value = "synthetic-staff",
            ), Claim(key = "person_id", value = "synthetic-staff"),
        ],
    )
    fun `verified staff can reach scoped read while other entity is forbidden`() {
        val id = UUID.randomUUID()
        runBlocking {
            seedEntityGrant(pool, "synthetic-staff", "allowed-entity")
            evaluations.appendOrFind(
                RecordedRegimeEvaluation(
                    id,
                    EvaluationScope("allowed-entity", "establishment-1", "arrangement-1"),
                    "snapshot-${UUID.randomUUID()}",
                    Instant.parse("2030-01-01T00:00:00Z"),
                    emptyList(),
                ),
                StaffIdentity("synthetic-staff", "synthetic-staff", false),
            )
        }
        val body = given().get(
            "$BASE/allowed-entity/establishments/establishment-1/arrangements/arrangement-1/regime-evaluations/$id",
        )
            .then().statusCode(200).extract().asString()
        assertTrue(OpenApiWireValidator().violations(body, "$SPEC_BASE/regime-evaluations/{evaluationId}").isEmpty())
        val listPath = "$BASE/allowed-entity/establishments/establishment-1" +
            "/arrangements/arrangement-1/regime-evaluations"
        val page = given().queryParam("limit", 1).get(listPath).then().statusCode(200).extract().asString()
        assertTrue(OpenApiWireValidator().violations(page, "$SPEC_BASE/regime-evaluations").isEmpty())
        given().queryParam("limit", 101).get(listPath).then().statusCode(400)
        given().get(listPath.replace("allowed-entity", "other-entity")).then().statusCode(403)
        given().get(
            "$BASE/other-entity/establishments/establishment-1/arrangements/arrangement-1/regime-evaluations/$id",
        )
            .then().statusCode(403)
        runBlocking {
            pool.preparedQuery(
                "UPDATE resilience_entity_access_grants SET revoked_at=now(),revoked_by='synthetic-revoker' " +
                    "WHERE person_id=$1 AND entity_id=$2",
            ).execute(Tuple.of("synthetic-staff", "allowed-entity")).awaitSuspending()
        }
        given().get(
            "$BASE/allowed-entity/establishments/establishment-1/arrangements/arrangement-1/regime-evaluations/$id",
        )
            .then().statusCode(403)
        given().get(listPath).then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "synthetic-staff", roles = ["ROLE_COMPLIANCE"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "synthetic-subject"),
            Claim(
                key = "preferred_username",
                value = "synthetic-staff",
            ), Claim(key = "person_id", value = "synthetic-staff"),
        ],
    )
    fun `null collection members are rejected through HTTP`() {
        runBlocking { seedEntityGrant(pool, "synthetic-staff", "allowed-entity") }
        val root = "$BASE/allowed-entity/establishments/establishment-1/arrangements/arrangement-1"
        val pack = """{"id":"p","version":1,"effectiveFrom":"2030-01-01T00:00:00Z", "effectiveUntil":null,
            "payload":{},"contentHash":"x","envelopeHash":"x", "approval":
            {"policyRef":"p","maker":"a","checker":"b","decidedAt":"2030-01-01T00:00:00Z"},
            "approvalPolicy":"p","signature":{"keyId":"k","algorithm":"a","value":"v"},
            "legalSources":[null],"owner":"o"}
        """.trimIndent()
        given().contentType("application/json").body(pack).post("$root/regime-packs").then().statusCode(400)
        val snapshot = """{"snapshot":{"id":"s","scope":{"entityId":"allowed-entity",
            "establishmentId":"establishment-1","arrangementId":"arrangement-1"},
            "asOf":"2030-01-01T00:00:00Z","facts":{"ACTIVITY":null},"candidateRegimes":["test"]},
            "contentHash":"x","signature":{"keyId":"k","algorithm":"a","value":"v"}}
        """.trimIndent()
        given().contentType(
            "application/json",
        ).body(snapshot).post("$root/regime-fact-snapshots").then().statusCode(400)
        val nullCandidate = snapshot.replace(
            "\"facts\":{\"ACTIVITY\":null},\"candidateRegimes\":[\"test\"]",
            "\"facts\":{},\"candidateRegimes\":[null]",
        )
        given().contentType(
            "application/json",
        ).body(nullCandidate).post("$root/regime-fact-snapshots").then().statusCode(400)
    }

    @Test
    @TestSecurity(user = "synthetic-staff", roles = ["ROLE_COMPLIANCE"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "synthetic-subject"),
            Claim(
                key = "preferred_username",
                value = "synthetic-staff",
            ), Claim(key = "person_id", value = "synthetic-staff"),
        ],
    )
    fun `scoped HTTP evaluation posts the path entity and pack GET stays inside that scope`() {
        val scope = EvaluationScope("allowed-entity", "establishment-1", "arrangement-1")
        val otherEstablishment = scope.copy(establishmentId = "establishment-2")
        val pack = signedPack("contract-regime")
        runBlocking { seedActivatedSnapshot(scope, pack) }
        val root = "$BASE/allowed-entity/establishments/establishment-1/arrangements/arrangement-1"
        val evaluated = given().contentType("application/json").body("""{"snapshotId":"contract-snapshot"}""")
            .post("$root/regime-evaluations").then().statusCode(200).extract().asString()
        assertTrue(
            OpenApiWireValidator().violations(evaluated, "$SPEC_BASE/regime-evaluations/{evaluationId}").isEmpty(),
        )
        val evaluationId = mapper.readTree(evaluated).get("id").asText()
        given().get("$root/regime-evaluations/$evaluationId").then().statusCode(200)
        given().contentType("application/json").body("""{"snapshotId":"contract-snapshot"}""")
            .post("$BASE/other-entity/establishments/establishment-1/arrangements/arrangement-1/regime-evaluations")
            .then().statusCode(403)
        val packBody = given().get(
            "$root/regime-packs/${pack.id}/versions/1",
        ).then().statusCode(200).extract().asString()
        assertTrue(
            OpenApiWireValidator().violations(
                packBody,
                "$SPEC_BASE/regime-packs/{regimeId}/versions/{version}",
            ).isEmpty(),
        )
        given().get(
            "$BASE/allowed-entity/establishments/establishment-2/arrangements/arrangement-1/" +
                "regime-packs/${pack.id}/versions/1",
        ).then().statusCode(404)
        runBlocking {
            assertEquals(pack.envelopeHash, packs.findPack(scope, pack.id, 1)?.envelopeHash)
            assertEquals(null, packs.findPack(otherEstablishment, pack.id, 1))
        }
    }

    @Test
    @TestSecurity(user = "service-account-untrusted", roles = ["ROLE_COMPLIANCE"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "untrusted"), Claim(key = "sub", value = "machine-id"),
            Claim(
                key = "preferred_username",
                value = "service-account-untrusted",
            ), Claim(key = "person_id", value = "synthetic-staff"),
        ],
    )
    fun `machine token is refused even with staff-looking roles and person claim`() {
        given().get(
            "$BASE/allowed-entity/establishments/establishment-1/arrangements/arrangement-1/regime-evaluations/${UUID.randomUUID()}",
        )
            .then().statusCode(403)
    }

    private suspend fun seedActivatedSnapshot(scope: EvaluationScope, pack: PublishedRegimePack) {
        val maker = StaffIdentity("synthetic-staff", "synthetic-staff", true)
        val checker = StaffIdentity("synthetic-checker", "synthetic-checker", true)
        seedEntityGrant(pool, "synthetic-staff", scope.entityId)
        pool.preparedQuery(
            """
            INSERT INTO resilience_entity_access_grants
                (grant_id,person_id,entity_id,approved_by,requested_by,approved_at,valid_from,expires_at,approval_ref)
            VALUES ($1,$2,$3,'synthetic-approver','synthetic-maker',now(),
                    now()-interval '1 minute',now()+interval '1 day','synthetic')
            """.trimIndent(),
        ).execute(Tuple.of(UUID.randomUUID(), "synthetic-checker", scope.entityId)).awaitSuspending()
        packs.publish(pack, scope, maker)
        val start = Instant.now().plusSeconds(3_600).truncatedTo(ChronoUnit.SECONDS)
        val intent = RegimeActivationIntent(
            scope,
            pack.id,
            pack.version,
            pack.envelopeHash,
            0,
            start,
            null,
            "contract activation",
        )
        val proposed = activations.propose(intent, "contract-activate", maker)
        val proposalId = UUID.fromString(proposed.proposal.id)
        activations.approve(scope, pack.id, proposalId, 1, checker)
        activations.activate(scope, pack.id, proposalId, 2, maker)
        publishSnapshot(scope, "contract-snapshot", start.plusSeconds(60), maker)
    }

    private suspend fun publishSnapshot(scope: EvaluationScope, id: String, asOf: Instant, staff: StaffIdentity) {
        val snapshot = StoredRegimeSnapshot(
            id,
            scope,
            asOf,
            mapOf(
                ScopeDimension.INSTITUTION_TYPE to
                    StoredScopeFact(StoredFactState.VERIFIED, "bank", "synthetic-evidence"),
            ),
            setOf("contract-regime"),
        )
        val hash = Rfc8785HashProfile.hash { snapshot.canonicalValue() }
        val signature = sign(hash, "source-key", sourcePrivateKey, PgRegimeSnapshotStore.SIGNING_PROFILE)
        snapshots.publish(scope, SignedRegimeSnapshot(snapshot, hash, signature), staff)
    }

    private fun signedPack(id: String): PublishedRegimePack {
        val at = Instant.parse("2020-01-01T00:00:00Z")
        val payload = RegimePack(
            id,
            "synthetic-authority",
            ProfileKind.NATIONAL,
            listOf(ScopePredicate(ScopeDimension.INSTITUTION_TYPE, setOf("bank"))),
            listOf(SourceRevision("source", "authority", "1", "synthetic")),
            listOf(RegimeRequirement("$id.review", ObligationNature.LAW, setOf("source"), setOf("review"))),
        )
        val approval = ArtifactApproval("synthetic-policy", "publisher", "reviewer", at)
        val artifact = GovernedArtifact.seal(RegimePack.ARTIFACT_TYPE, id, 1, at, payload).copy(
            schemaRef = RegimePack.SCHEMA_REF,
            approval = approval,
            approvalPolicy = approval.policyRef,
            legalSources = listOf("source"),
            owner = "synthetic-owner",
        )
        val digest = artifact.envelopeHash()
        val signature = sign(digest, "test-key", privateKey, ArtifactSignature.SIGNING_INPUT_ENVELOPE_HASH_V1)
        return PublishedRegimePack(
            id, 1, at, null, mapper.valueToTree(payload.canonicalValue()), artifact.contentHash, digest,
            approval, approval.policyRef, signature, artifact.legalSources, "synthetic-owner",
        )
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
        const val BASE = "/api/v1/entities"
        const val SPEC_BASE = "/api/v1/entities/{entityId}/establishments/{establishmentId}" +
            "/arrangements/{arrangementId}"
    }
}
