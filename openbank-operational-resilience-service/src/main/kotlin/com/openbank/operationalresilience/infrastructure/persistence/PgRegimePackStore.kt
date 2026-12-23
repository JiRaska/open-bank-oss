// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.governance.StaffIdentity
import com.openbank.libs.governed.GovernedArtifactVerifier
import com.openbank.libs.governed.GovernedVerification
import com.openbank.libs.governed.HashProfileRegistry
import com.openbank.operationalresilience.domain.EvaluationScope
import com.openbank.operationalresilience.infrastructure.pack.PublishedRegimePack
import com.openbank.operationalresilience.infrastructure.pack.PublishedRegimePackCodec
import com.openbank.operationalresilience.infrastructure.pack.RegimeSignatureVerifier
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Row
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant

@ApplicationScoped
class PgRegimePackStore(
    private val pool: PgPool,
    private val transactions: RegimeGrantedTransaction,
    private val mapper: ObjectMapper,
    private val codec: PublishedRegimePackCodec,
    private val signatures: RegimeSignatureVerifier,
) {
    suspend fun publish(pack: PublishedRegimePack, scope: EvaluationScope, staff: StaffIdentity): PublishedRegimePack {
        verify(pack, pack.effectiveFrom)
        return transactions.execute(staff.person ?: throw AccessDenied(), scope.entityId) { conn ->
            conn.preparedQuery(
                """
                INSERT INTO resilience_regime_packs
                    (entity_id,establishment_id,arrangement_id,regime_id,version,content_hash,envelope_hash,
                    artifact_json,recorded_at)
                VALUES ($1,$2,$3,$4,$5,$6,$7,$8,now())
                ON CONFLICT (entity_id, establishment_id, arrangement_id, regime_id, version) DO NOTHING
                """.trimIndent(),
            ).execute(
                Tuple.tuple().addString(scope.entityId).addString(scope.establishmentId).addString(scope.arrangementId)
                    .addString(
                        pack.id,
                    ).addInteger(pack.version).addString(pack.contentHash).addString(pack.envelopeHash)
                    .addString(mapper.writeValueAsString(pack)),
            )
                .awaitSuspending()
            val retained =
                conn.preparedQuery(
                    """
                    SELECT artifact_json FROM resilience_regime_packs
                    WHERE entity_id=$1 AND establishment_id=$2 AND arrangement_id=$3 AND regime_id=$4 AND version=$5
                    """.trimIndent(),
                )
                    .execute(
                        Tuple.of(scope.entityId, scope.establishmentId, scope.arrangementId, pack.id, pack.version),
                    ).awaitSuspending().firstOrNull()?.let(::decodePack)
                    ?: error("Published regime pack absent")
            if (retained.envelopeHash != pack.envelopeHash) throw Conflict("Pack version already published")
            retained
        }
    }

    suspend fun findPack(scope: EvaluationScope, regime: String, version: Int): PublishedRegimePack? =
        pool.preparedQuery(
            """
        SELECT artifact_json FROM resilience_regime_packs
        WHERE entity_id=$1 AND establishment_id=$2 AND arrangement_id=$3 AND regime_id=$4 AND version=$5
            """.trimIndent(),
        ).execute(Tuple.of(scope.entityId, scope.establishmentId, scope.arrangementId, regime, version))
            .awaitSuspending().firstOrNull()?.let { decodePack(it) }

    fun verify(pack: PublishedRegimePack, at: Instant) {
        val result = GovernedArtifactVerifier.verifyNewPublication(
            codec.parse(pack),
            HashProfileRegistry.governedDefault(),
            signatures,
            at,
            pack.envelopeHash,
        )
        if (result is GovernedVerification.Refused) {
            throw Conflict(
                "Signed regime pack verification refused",
                internalDetail = result.reason.code,
            )
        }
    }

    fun decodePack(row: Row): PublishedRegimePack =
        mapper.readValue(row.getString("artifact_json"), PublishedRegimePack::class.java)
}
