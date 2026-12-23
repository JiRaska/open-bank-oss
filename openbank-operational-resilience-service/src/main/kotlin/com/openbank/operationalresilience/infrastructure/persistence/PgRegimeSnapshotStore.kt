// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.governance.StaffIdentity
import com.openbank.libs.governed.ArtifactSignature
import com.openbank.libs.governed.Rfc8785HashProfile
import com.openbank.libs.governed.SignatureVerdict
import com.openbank.operationalresilience.domain.EvaluationScope
import com.openbank.operationalresilience.infrastructure.pack.RegimeSnapshotSignatureVerifier
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Row
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** Signature must originate from the separately configured approved institutional fact source. */
data class SignedRegimeSnapshot(
    val snapshot: StoredRegimeSnapshot,
    val contentHash: String,
    val signature: ArtifactSignature,
)

@ApplicationScoped
class PgRegimeSnapshotStore(
    private val pool: PgPool,
    private val mapper: ObjectMapper,
    private val verifier: RegimeSnapshotSignatureVerifier,
    private val transactions: RegimeGrantedTransaction,
) {
    suspend fun publish(
        scope: EvaluationScope,
        signed: SignedRegimeSnapshot,
        staff: StaffIdentity,
    ): StoredRegimeSnapshot {
        val personId = staff.person?.takeIf { scope == signed.snapshot.scope } ?: throw AccessDenied()
        verify(signed)
        val snapshot = signed.snapshot
        return transactions.execute(personId, scope.entityId) { conn ->
            conn.preparedQuery(
                """
                INSERT INTO resilience_regime_fact_snapshots
                    (entity_id,establishment_id,arrangement_id,snapshot_id,as_of,
                    snapshot_json,content_hash,signer_key_id,signature_json)
                VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9) ON CONFLICT DO NOTHING
                """.trimIndent(),
            ).execute(
                params(scope, snapshot.id).addOffsetDateTime(snapshot.asOf.atOffset(ZoneOffset.UTC))
                    .addString(mapper.writeValueAsString(snapshot)).addString(signed.contentHash)
                    .addString(signed.signature.keyId).addString(mapper.writeValueAsString(signed.signature)),
            ).awaitSuspending()
            val row = conn.preparedQuery(SELECT).execute(params(scope, snapshot.id)).awaitSuspending().first()
            val retained = decode(row)
            if (retained.contentHash != signed.contentHash) throw Conflict("Snapshot identity already published")
            retained.snapshot
        }
    }

    suspend fun find(scope: EvaluationScope, id: String): StoredRegimeSnapshot? =
        pool.preparedQuery(SELECT).execute(params(scope, id)).awaitSuspending().firstOrNull()?.let { row ->
            val retained = decode(row)
            check(retained.snapshot.scope == scope && retained.snapshot.id == id)
            retained.snapshot
        }

    private fun decode(row: Row): SignedRegimeSnapshot {
        val snapshot = mapper.readValue(row.getString("snapshot_json"), StoredRegimeSnapshot::class.java)
        val signature = mapper.readValue(row.getString("signature_json"), ArtifactSignature::class.java)
        check(
            snapshot.asOf == row.getOffsetDateTime("as_of").toInstant() &&
                signature.keyId == row.getString("signer_key_id"),
        )
        return SignedRegimeSnapshot(snapshot, row.getString("content_hash"), signature).also(::verify)
    }

    private fun verify(signed: SignedRegimeSnapshot) {
        val snapshot = signed.snapshot
        require(snapshot.asOf == snapshot.asOf.truncatedTo(ChronoUnit.MICROS))
        snapshot.toSnapshot()
        val digest = Rfc8785HashProfile.hash { snapshot.canonicalValue() }
        if (digest != signed.contentHash ||
            signed.signature.signingInputProfile != SIGNING_PROFILE ||
            verifier.verify(digest, signed.signature) != SignatureVerdict.VALID
        ) {
            throw Conflict("Institutional fact snapshot signature refused")
        }
    }

    private fun params(scope: EvaluationScope, id: String): Tuple =
        Tuple.of(scope.entityId, scope.establishmentId, scope.arrangementId, id)

    companion object {
        const val SIGNING_PROFILE = "resilience-scope-snapshot-v1/content-hash"
        private const val SELECT = """
            SELECT snapshot_json,as_of,content_hash,signer_key_id,signature_json
            FROM resilience_regime_fact_snapshots
            WHERE entity_id=$1 AND establishment_id=$2 AND arrangement_id=$3 AND snapshot_id=$4
        """
    }
}
