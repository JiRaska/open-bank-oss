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
                    (regime_id,version,content_hash,envelope_hash,artifact_json,recorded_at)
                VALUES ($1,$2,$3,$4,$5,now()) ON CONFLICT (regime_id,version) DO NOTHING
                """.trimIndent(),
            ).execute(
                Tuple.of(pack.id, pack.version, pack.contentHash, pack.envelopeHash, mapper.writeValueAsString(pack)),
            )
                .awaitSuspending()
            val retained =
                conn.preparedQuery(
                    "SELECT artifact_json FROM resilience_regime_packs WHERE regime_id=$1 AND version=$2",
                )
                    .execute(Tuple.of(pack.id, pack.version)).awaitSuspending().firstOrNull()?.let(::decodePack)
                    ?: error("Published regime pack absent")
            if (retained.envelopeHash != pack.envelopeHash) throw Conflict("Pack version already published")
            retained
        }
    }

    suspend fun findPack(regime: String, version: Int): PublishedRegimePack? = pool.preparedQuery(
        "SELECT artifact_json FROM resilience_regime_packs WHERE regime_id=$1 AND version=$2",
    ).execute(Tuple.of(regime, version)).awaitSuspending().firstOrNull()?.let { decodePack(it) }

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
