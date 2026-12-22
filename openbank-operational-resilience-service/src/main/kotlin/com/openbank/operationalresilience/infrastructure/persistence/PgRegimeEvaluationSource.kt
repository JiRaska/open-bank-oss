// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.operationalresilience.application.RegimeEvaluationSource
import com.openbank.operationalresilience.domain.EvaluationScope
import com.openbank.operationalresilience.domain.RegimeActivation
import com.openbank.operationalresilience.domain.ScopeDimension
import com.openbank.operationalresilience.domain.ScopeFact
import com.openbank.operationalresilience.domain.ScopeSnapshot
import com.openbank.operationalresilience.infrastructure.pack.PublishedRegimePack
import com.openbank.operationalresilience.infrastructure.pack.PublishedRegimePackCodec
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant
import java.time.ZoneOffset

/** Snapshots are supplied by the approved institutional fact-source adapter, not by evaluation requests. */
@ApplicationScoped
class PgRegimeEvaluationSource(
    private val pool: PgPool,
    private val mapper: ObjectMapper,
    private val codec: PublishedRegimePackCodec,
    private val snapshots: PgRegimeSnapshotStore,
) : RegimeEvaluationSource {
    override suspend fun findSnapshot(scope: EvaluationScope, snapshotId: String): ScopeSnapshot? =
        snapshots.find(scope, snapshotId)?.toSnapshot()

    override suspend fun candidateRegimes(snapshot: ScopeSnapshot): Set<String> =
        requireNotNull(snapshots.find(snapshot.scope, snapshot.id)).candidateRegimes

    override suspend fun activations(snapshot: ScopeSnapshot): List<RegimeActivation> {
        val scope = snapshot.scope
        return pool.preparedQuery(
            """
            SELECT a.*,p.artifact_json
            FROM resilience_regime_activations a JOIN resilience_regime_packs p
                ON a.entity_id=p.entity_id AND a.establishment_id=p.establishment_id
               AND a.arrangement_id=p.arrangement_id AND a.regime_id=p.regime_id
               AND a.version=p.version AND a.envelope_hash=p.envelope_hash
            WHERE a.entity_id=$1 AND a.establishment_id=$2 AND a.arrangement_id=$3
              AND a.effective_from <= $4
              AND (a.effective_until IS NULL OR a.effective_until > $4)
            ORDER BY a.regime_id,a.scope_revision
            """.trimIndent(),
        ).execute(
            Tuple.of(
                scope.entityId,
                scope.establishmentId,
                scope.arrangementId,
                snapshot.asOf.atOffset(ZoneOffset.UTC),
            ),
        )
            .awaitSuspending().map { row ->
                val pack = mapper.readValue(row.getString("artifact_json"), PublishedRegimePack::class.java)
                RegimeActivation(
                    scope,
                    codec.parse(pack),
                    row.getString("envelope_hash"),
                    row.getOffsetDateTime("effective_from").toInstant(),
                    row.getOffsetDateTime("effective_until")?.toInstant(),
                    row.getString("approval_ref"),
                )
            }
    }
}

enum class StoredFactState { VERIFIED, UNKNOWN, CONFLICTING }

data class StoredScopeFact(val state: StoredFactState, val value: String? = null, val evidenceRef: String? = null) {
    init {
        if (state == StoredFactState.VERIFIED) {
            require(!value.isNullOrBlank() && !evidenceRef.isNullOrBlank())
        } else {
            require(value == null && evidenceRef == null)
        }
    }

    fun canonicalValue(): Map<String, Any?> = mapOf(
        "state" to state.name,
        "value" to value,
        "evidenceRef" to evidenceRef,
    )

    fun toFact(): ScopeFact = when (state) {
        StoredFactState.VERIFIED -> ScopeFact.Verified(requireNotNull(value), requireNotNull(evidenceRef))
        StoredFactState.UNKNOWN -> ScopeFact.Unknown
        StoredFactState.CONFLICTING -> ScopeFact.Conflicting
    }
}

data class StoredRegimeSnapshot(
    val id: String,
    val scope: EvaluationScope,
    val asOf: Instant,
    val facts: Map<ScopeDimension, StoredScopeFact>,
    val candidateRegimes: Set<String>,
) {
    init {
        require(id.isNotBlank() && candidateRegimes.isNotEmpty() && candidateRegimes.none(String::isBlank))
    }

    fun canonicalValue(): Map<String, Any> = mapOf(
        "format" to "resilience-scope-snapshot-v1",
        "id" to id,
        "scope" to
            mapOf(
                "entityId" to scope.entityId,
                "establishmentId" to scope.establishmentId,
                "arrangementId" to scope.arrangementId,
            ),
        "asOf" to asOf.toString(),
        "facts" to facts.entries.associate { it.key.name to it.value.canonicalValue() },
        "candidateRegimes" to candidateRegimes.sorted(),
    )

    fun toSnapshot(): ScopeSnapshot = ScopeSnapshot(id, scope, asOf, facts.mapValues { it.value.toFact() })
}
