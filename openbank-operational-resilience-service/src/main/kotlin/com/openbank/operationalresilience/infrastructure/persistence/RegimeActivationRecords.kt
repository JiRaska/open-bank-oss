// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.domain.error.NotFound
import com.openbank.libs.governance.StaffIdentity
import com.openbank.operationalresilience.domain.ActivationProposalRecord
import com.openbank.operationalresilience.domain.EvaluationScope
import com.openbank.operationalresilience.domain.RegimeActivationIntent
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.sqlclient.Row
import io.vertx.mutiny.sqlclient.SqlConnection
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

@ApplicationScoped
class RegimeActivationRecords(
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val outbox: RegimeAuditOutbox,
) {
    suspend fun validateRollback(conn: SqlConnection, intent: RegimeActivationIntent, prior: UUID) {
        val row = conn.preparedQuery(
            """
            SELECT version,envelope_hash,scope_revision FROM resilience_regime_activations
            WHERE entity_id=$1 AND establishment_id=$2 AND arrangement_id=$3 AND regime_id=$4 AND id=$5
            """.trimIndent(),
        ).execute(scopeParams(intent.scope, intent.regimeId).addUUID(prior)).awaitSuspending().firstOrNull()
            ?: throw NotFound("Prior activation not found")
        if (row.getInteger("version") != intent.version ||
            row.getString("envelope_hash") != intent.envelopeHash ||
            row.getLong("scope_revision") >= intent.expectedScopeRevision
        ) {
            throw Conflict("Rollback must reference an earlier exact signed activation")
        }
    }

    suspend fun rejectUncloseableOverlap(conn: SqlConnection, intent: RegimeActivationIntent) {
        val overlap = conn.preparedQuery(
            """
            SELECT id FROM resilience_regime_activations
            WHERE entity_id=$1 AND establishment_id=$2 AND arrangement_id=$3 AND regime_id=$4
              AND effective_from >= $5
              AND ($6::timestamptz IS NULL OR effective_from < $6)
            LIMIT 1
            """.trimIndent(),
        ).execute(
            scopeParams(intent.scope, intent.regimeId)
                .addOffsetDateTime(intent.effectiveFrom.atOffset(ZoneOffset.UTC))
                .addOffsetDateTime(intent.effectiveUntil?.atOffset(ZoneOffset.UTC)),
        ).awaitSuspending().firstOrNull()
        if (overlap != null) throw Conflict("Overlapping activation interval")
    }

    suspend fun appendActivation(conn: SqlConnection, proposal: ActivationProposalRecord, staff: StaffIdentity) {
        val intent = proposal.proposal.action
        closeSupersededActivations(conn, intent)
        rejectUncloseableOverlap(conn, intent)
        conn.preparedQuery(
            """
            INSERT INTO resilience_regime_activations (id,entity_id,establishment_id,arrangement_id,regime_id,version,
            envelope_hash,scope_revision,effective_from,effective_until,approval_ref,activated_by,recorded_at)
            VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,now())
            """.trimIndent(),
        ).execute(
            Tuple.tuple().addUUID(UUID.fromString(proposal.proposal.id)).addString(intent.scope.entityId)
                .addString(
                    intent.scope.establishmentId,
                ).addString(intent.scope.arrangementId).addString(intent.regimeId)
                .addInteger(intent.version).addString(intent.envelopeHash).addLong(intent.expectedScopeRevision + 1)
                .addOffsetDateTime(intent.effectiveFrom.atOffset(ZoneOffset.UTC))
                .addOffsetDateTime(intent.effectiveUntil?.atOffset(ZoneOffset.UTC)).addString(proposal.proposal.id)
                .addString(staff.account),
        ).awaitSuspending()
        conn.preparedQuery(
            """
            UPDATE resilience_regime_activation_scopes SET revision=revision+1
            WHERE entity_id=$1 AND establishment_id=$2 AND arrangement_id=$3 AND regime_id=$4 AND revision=$5
            """.trimIndent(),
        ).execute(
            scopeParams(intent.scope, intent.regimeId).addLong(intent.expectedScopeRevision),
        ).awaitSuspending().also {
            check(it.rowCount() == 1)
        }
    }

    suspend fun lockScope(conn: SqlConnection, scope: EvaluationScope, regime: String): Long {
        conn.preparedQuery(
            """
            INSERT INTO resilience_regime_activation_scopes(entity_id,establishment_id,arrangement_id,regime_id)
            VALUES ($1,$2,$3,$4) ON CONFLICT DO NOTHING
            """.trimIndent(),
        ).execute(scopeParams(scope, regime)).awaitSuspending()
        return conn.preparedQuery(
            """
            SELECT revision FROM resilience_regime_activation_scopes
            WHERE entity_id=$1 AND establishment_id=$2 AND arrangement_id=$3 AND regime_id=$4 FOR UPDATE
            """.trimIndent(),
        ).execute(scopeParams(scope, regime)).awaitSuspending().first().getLong("revision")
    }

    suspend fun loadProposal(
        conn: SqlConnection,
        scope: EvaluationScope,
        regime: String,
        id: UUID,
    ): ActivationProposalRecord = conn.preparedQuery(
        """
            SELECT proposal_json FROM resilience_regime_activation_proposals
            WHERE entity_id=$1 AND establishment_id=$2 AND arrangement_id=$3 AND regime_id=$4 AND id=$5
        """.trimIndent(),
    ).execute(scopeParams(scope, regime).addUUID(id)).awaitSuspending().firstOrNull()?.let(::decodeProposal)
        ?: throw NotFound("Activation proposal not found")

    suspend fun audit(
        conn: SqlConnection,
        proposal: ActivationProposalRecord,
        staff: StaffIdentity,
        eventType: String,
    ) {
        outbox.append(
            conn,
            UUID.fromString(proposal.proposal.id),
            eventType,
            now(),
            staff,
            mapOf("proposal" to proposal),
        )
    }

    fun decodeProposal(row: Row): ActivationProposalRecord =
        mapper.readValue(row.getString("proposal_json"), ActivationProposalRecord::class.java)

    private suspend fun closeSupersededActivations(conn: SqlConnection, intent: RegimeActivationIntent) {
        conn.preparedQuery(
            """
            UPDATE resilience_regime_activations
            SET effective_until=$5
            WHERE entity_id=$1 AND establishment_id=$2 AND arrangement_id=$3 AND regime_id=$4
              AND effective_from < $5
              AND (effective_until IS NULL OR effective_until > $5)
            """.trimIndent(),
        ).execute(
            scopeParams(intent.scope, intent.regimeId)
                .addOffsetDateTime(intent.effectiveFrom.atOffset(ZoneOffset.UTC)),
        ).awaitSuspending()
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun scopeParams(scope: EvaluationScope, regime: String): Tuple =
        Tuple.of(scope.entityId, scope.establishmentId, scope.arrangementId, regime)
}
