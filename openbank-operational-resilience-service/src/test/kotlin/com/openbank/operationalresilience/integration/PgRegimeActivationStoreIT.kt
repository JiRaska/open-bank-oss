// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.governance.ProposalState
import com.openbank.libs.governance.StaffIdentity
import com.openbank.libs.governed.ArtifactApproval
import com.openbank.libs.governed.ArtifactSignature
import com.openbank.libs.governed.GovernedArtifact
import com.openbank.libs.governed.Rfc8785HashProfile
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
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Instant
import java.util.Base64
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(RegimePostgresTestResource::class, restrictToAnnotatedClass = true)
class PgRegimeActivationStoreIT {
    @Inject
    lateinit var store: PgRegimeActivationStore

    @Inject
    lateinit var packs: PgRegimePackStore

    @Inject
    lateinit var snapshotsStore: PgRegimeSnapshotStore

    @Inject
    lateinit var pool: PgPool

    @Inject
    lateinit var mapper: ObjectMapper

    @Inject
    lateinit var source: PgRegimeEvaluationSource

    @Inject
    lateinit var verifier: RegimeSignatureVerifier

    @ConfigProperty(name = "test.regime-signing.private-key")
    lateinit var privateKey: String

    @ConfigProperty(name = "test.snapshot-signing.private-key")
    lateinit var sourcePrivateKey: String

    private val maker = StaffIdentity("maker", "person-maker", true)
    private val checker = StaffIdentity("checker", "person-checker", true)

    @Test
    fun `signed activation maker checker rollback and outbox are retained on real postgres`(): Unit = runBlocking {
        val regime = "synthetic-${UUID.randomUUID()}"
        val scope = EvaluationScope("entity-${UUID.randomUUID()}", "establishment-1", "arrangement-1")
        seedEntityGrant(pool, requireNotNull(maker.person), scope.entityId)
        seedEntityGrant(pool, requireNotNull(checker.person), scope.entityId)
        val first = signed(regime, 1)
        val second = signed(regime, 2)
        packs.publish(first, scope, maker)
        packs.publish(second, scope, maker)
        assertEquals(first.envelopeHash, packs.publish(first, scope, maker).envelopeHash)

        val start = Instant.now().plusSeconds(86_400).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        val initial = intent(scope, first, 0, start)
        val proposed = store.propose(initial, "initial", maker)
        assertEquals(proposed, store.propose(initial, "initial", maker))
        val id = UUID.fromString(proposed.proposal.id)
        assertThrows(Conflict::class.java) {
            runBlocking { store.approve(scope, regime, id, 1, maker.copy(account = "maker-alt")) }
        }
        assertThrows(Conflict::class.java) {
            runBlocking { store.activate(scope, regime, id, 1, checker) }
        }
        assertThrows(com.openbank.libs.domain.error.AccessDenied::class.java) {
            runBlocking { store.approve(scope.copy(entityId = "other"), regime, id, 1, checker) }
        }
        val approved = store.approve(scope, regime, id, 1, checker)
        assertEquals(ProposalState.APPROVED, approved.proposal.state)
        assertEquals(ProposalState.EXECUTED, store.activate(scope, regime, id, 2, maker).proposal.state)
        assertEquals(3L, outboxCount(id))

        val nextId = execute(intent(scope, second, 1, start.plusSeconds(60)), "second")
        val rollbackId = execute(intent(scope, first, 2, start.plusSeconds(120)).copy(rollbackOf = id), "rollback")
        assertEquals(3L, outboxCount(nextId))
        assertEquals(3L, outboxCount(rollbackId))
        val rows = pool.preparedQuery(
            "SELECT version FROM resilience_regime_activations WHERE regime_id=$1 ORDER BY scope_revision",
        ).execute(Tuple.of(regime)).awaitSuspending().map { it.getInteger("version") }
        assertEquals(listOf(1, 2, 1), rows)
        val closed = pool.preparedQuery(
            """
            SELECT effective_until FROM resilience_regime_activations
            WHERE regime_id=$1 ORDER BY scope_revision
            """.trimIndent(),
        ).execute(Tuple.of(regime)).awaitSuspending().map { it.getOffsetDateTime("effective_until")?.toInstant() }
        assertEquals(listOf(start.plusSeconds(60), start.plusSeconds(120), null), closed)
        assertHistoricalReplay(scope, regime, start)
        pool.preparedQuery(
            "UPDATE resilience_entity_access_grants SET revoked_at=now(),revoked_by='synthetic-revoker' " +
                "WHERE person_id=$1 AND entity_id=$2",
        ).execute(Tuple.of(maker.person, scope.entityId)).awaitSuspending()
        assertThrows(com.openbank.libs.domain.error.AccessDenied::class.java) {
            runBlocking { store.propose(intent(scope, second, 3, start.plusSeconds(180)), "revoked", maker) }
        }
    }

    @Test
    fun `failed outbox insert rolls back activation and approval execution`(): Unit = runBlocking {
        val regime = "atomic-${UUID.randomUUID()}"
        val scope = EvaluationScope("entity-${UUID.randomUUID()}", "establishment-1", "arrangement-1")
        seedEntityGrant(pool, requireNotNull(maker.person), scope.entityId)
        seedEntityGrant(pool, requireNotNull(checker.person), scope.entityId)
        val pack = signed(regime, 1)
        packs.publish(pack, scope, maker)
        val start = Instant.now().plusSeconds(86_400).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        val proposed = store.propose(intent(scope, pack, 0, start), "atomic", maker)
        val id = UUID.fromString(proposed.proposal.id)
        store.approve(scope, regime, id, 1, checker)
        pool.query(
            "ALTER TABLE operational_resilience_outbox ADD CONSTRAINT reject_test_activation " +
                "CHECK (event_type <> 'RegimeActivationExecuted' OR aggregate_id <> '$id'::uuid)",
        ).execute().awaitSuspending()
        try {
            assertThrows(RuntimeException::class.java) { runBlocking { store.activate(scope, regime, id, 2, maker) } }
            assertEquals(2L, outboxCount(id))
            val count = pool.preparedQuery("SELECT count(*) AS count FROM resilience_regime_activations WHERE id=$1")
                .execute(Tuple.of(id)).awaitSuspending().first().getLong("count")
            assertEquals(0L, count)
        } finally {
            pool.query(
                "ALTER TABLE operational_resilience_outbox DROP CONSTRAINT reject_test_activation",
            ).execute().awaitSuspending()
        }
        assertEquals(ProposalState.EXECUTED, store.activate(scope, regime, id, 2, maker).proposal.state)
        assertEquals(3L, outboxCount(id))
    }

    private suspend fun assertHistoricalReplay(scope: EvaluationScope, regime: String, start: Instant) {
        val evaluator = RegimeEvaluator(verifier)
        val snapshots = listOf(start, start.plusSeconds(60), start.plusSeconds(120)).mapIndexed { index, at ->
            val snapshot = StoredRegimeSnapshot(
                "historical-$index",
                scope,
                at,
                mapOf(
                    ScopeDimension.INSTITUTION_TYPE to
                        StoredScopeFact(StoredFactState.VERIFIED, "bank", "synthetic-evidence"),
                ),
                setOf(regime),
            )
            val hash = Rfc8785HashProfile.hash { snapshot.canonicalValue() }
            val signature = sign(hash, "source-key", sourcePrivateKey, PgRegimeSnapshotStore.SIGNING_PROFILE)
            val signed = SignedRegimeSnapshot(snapshot, hash, signature)
            if (index == 0) {
                assertThrows(Conflict::class.java) {
                    runBlocking {
                        snapshotsStore.publish(
                            scope,
                            signed.copy(snapshot = snapshot.copy(candidateRegimes = setOf("forged"))),
                            maker,
                        )
                    }
                }
            }
            snapshotsStore.publish(scope, signed, maker)
            requireNotNull(source.findSnapshot(scope, snapshot.id))
        }
        val versions = snapshots.map { snapshot ->
            evaluator.evaluate(
                snapshot,
                source.candidateRegimes(snapshot),
                source.activations(snapshot),
            ).single().pack?.version
        }
        assertEquals(listOf(1, 2, 1), versions)
    }

    private suspend fun execute(intent: RegimeActivationIntent, key: String): UUID {
        val proposed = store.propose(intent, key, maker)
        val id = UUID.fromString(proposed.proposal.id)
        store.approve(intent.scope, intent.regimeId, id, 1, checker)
        store.activate(intent.scope, intent.regimeId, id, 2, maker)
        return id
    }

    private suspend fun outboxCount(id: UUID): Long = pool.preparedQuery(
        "SELECT count(*) AS count FROM operational_resilience_outbox WHERE aggregate_id=$1",
    ).execute(Tuple.of(id)).awaitSuspending().first().getLong("count")

    private fun intent(scope: EvaluationScope, pack: PublishedRegimePack, revision: Long, at: Instant) =
        RegimeActivationIntent(
            scope,
            pack.id,
            pack.version,
            pack.envelopeHash,
            revision,
            at,
            null,
            "synthetic approval",
        )

    private fun signed(id: String, version: Int): PublishedRegimePack {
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
        val artifact = GovernedArtifact.seal(RegimePack.ARTIFACT_TYPE, id, version, at, payload).copy(
            schemaRef = RegimePack.SCHEMA_REF,
            approval = approval,
            approvalPolicy = approval.policyRef,
            legalSources = listOf("source"),
            owner = "synthetic-owner",
        )
        val digest = artifact.envelopeHash()
        val signature = sign(digest, "test-key", privateKey, ArtifactSignature.SIGNING_INPUT_ENVELOPE_HASH_V1)
        return PublishedRegimePack(
            id, version, at, null, mapper.valueToTree(payload.canonicalValue()), artifact.contentHash, digest,
            approval, approval.policyRef, signature, artifact.legalSources, "synthetic-owner",
        )
    }
    private fun sign(hash: String, keyId: String, encoded: String, profile: String): ArtifactSignature {
        val key = KeyFactory.getInstance(
            "Ed25519",
        ).generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(encoded)))
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(key)
        signer.update(hash.toByteArray(Charsets.UTF_8))
        return ArtifactSignature(keyId, "Ed25519", Base64.getEncoder().encodeToString(signer.sign()), profile)
    }
}
