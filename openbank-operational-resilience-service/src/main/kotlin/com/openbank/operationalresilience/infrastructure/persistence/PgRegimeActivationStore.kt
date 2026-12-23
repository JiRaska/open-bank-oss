// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.domain.error.NotFound
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.governance.StaffIdentity
import com.openbank.operationalresilience.domain.ActivationProposalRecord
import com.openbank.operationalresilience.domain.EvaluationScope
import com.openbank.operationalresilience.domain.RegimeActivationIntent
import com.openbank.operationalresilience.infrastructure.pack.PublishedRegimePack
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.sqlclient.SqlConnection
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Every write transaction serializes on its entity/establishment/arrangement/regime revision row. */
@ApplicationScoped
class PgRegimeActivationStore(
    private val transactions: RegimeGrantedTransaction,
    private val mapper: ObjectMapper,
    private val packs: PgRegimePackStore,
    private val records: RegimeActivationRecords,
    private val clock: Clock,
) {
    suspend fun propose(
        intent: RegimeActivationIntent,
        idempotencyKey: String,
        staff: StaffIdentity,
    ): ActivationProposalRecord =
        transactions.execute(staff.person ?: throw AccessDenied(), intent.scope.entityId) { conn ->
            require(idempotencyKey.isNotBlank() && idempotencyKey.length <= MAX_IDEMPOTENCY_KEY_LENGTH)
            val revision = records.lockScope(conn, intent.scope, intent.regimeId)
            val existing = conn.preparedQuery(
                """
                SELECT proposal_json FROM resilience_regime_activation_proposals
                WHERE entity_id=$1 AND establishment_id=$2 AND arrangement_id=$3 AND regime_id=$4 AND idempotency_key=$5
                """.trimIndent(),
            ).execute(
                scopeParams(intent.scope, intent.regimeId).addString(idempotencyKey),
            ).awaitSuspending().firstOrNull()
            if (existing != null) {
                val retained = records.decodeProposal(existing)
                if (retained.proposal.action != intent || retained.proposal.proposerPersonId != staff.person) {
                    throw Conflict("Activation idempotency key already used")
                }
                return@execute retained
            }
            checkScopeRevision(intent, revision)
            validateIntent(conn, intent)
            val id = Ids.newId()
            val proposal = ActivationProposalRecord.propose(id, intent, staff, now())
            conn.preparedQuery(
                """
                INSERT INTO resilience_regime_activation_proposals
                (id,entity_id,establishment_id,arrangement_id,regime_id,idempotency_key,revision,proposal_json)
                VALUES ($1,$2,$3,$4,$5,$6,$7,$8)
                """.trimIndent(),
            ).execute(
                Tuple.tuple().addUUID(id).addString(intent.scope.entityId).addString(intent.scope.establishmentId)
                    .addString(intent.scope.arrangementId).addString(intent.regimeId).addString(idempotencyKey)
                    .addInteger(proposal.revision).addString(mapper.writeValueAsString(proposal)),
            ).awaitSuspending()
            records.audit(conn, proposal, staff, "RegimeActivationProposed")
            proposal
        }

    suspend fun approve(
        scope: EvaluationScope,
        regime: String,
        id: UUID,
        expectedRevision: Int,
        staff: StaffIdentity,
    ): ActivationProposalRecord = transition(scope, regime, id, expectedRevision, staff, execute = false)

    suspend fun activate(
        scope: EvaluationScope,
        regime: String,
        id: UUID,
        expectedRevision: Int,
        staff: StaffIdentity,
    ): ActivationProposalRecord = transition(scope, regime, id, expectedRevision, staff, execute = true)

    private suspend fun transition(
        scope: EvaluationScope,
        regime: String,
        id: UUID,
        expectedRevision: Int,
        staff: StaffIdentity,
        execute: Boolean,
    ): ActivationProposalRecord = transactions.execute(staff.person ?: throw AccessDenied(), scope.entityId) { conn ->
        val actualScopeRevision = records.lockScope(conn, scope, regime)
        val current = records.loadProposal(conn, scope, regime, id)
        val intent = current.proposal.action
        checkScopeRevision(intent, actualScopeRevision)
        validateIntent(conn, intent)
        val next = if (execute) {
            current.execute(
                expectedRevision,
                staff,
                now(),
            )
        } else {
            current.approve(expectedRevision, staff, now())
        }
        if (execute) records.appendActivation(conn, next, staff)
        conn.preparedQuery(
            "UPDATE resilience_regime_activation_proposals SET revision=$1,proposal_json=$2 " +
                "WHERE id=$3 AND revision=$4",
        ).execute(
            Tuple.of(next.revision, mapper.writeValueAsString(next), id, current.revision),
        ).awaitSuspending().also {
            check(it.rowCount() == 1)
        }
        records.audit(conn, next, staff, if (execute) "RegimeActivationExecuted" else "RegimeActivationApproved")
        next
    }

    private suspend fun validateIntent(conn: SqlConnection, intent: RegimeActivationIntent) {
        checkActivationTiming(intent, now())
        val pack = conn.preparedQuery(
            """
            SELECT artifact_json FROM resilience_regime_packs
            WHERE entity_id=$1 AND establishment_id=$2 AND arrangement_id=$3
              AND regime_id=$4 AND version=$5 AND envelope_hash=$6
            """.trimIndent(),
        ).execute(
            scopeParams(intent.scope, intent.regimeId).addInteger(intent.version).addString(intent.envelopeHash),
        ).awaitSuspending().firstOrNull()?.let(packs::decodePack) ?: throw NotFound("Signed regime pack not found")
        packs.verify(pack, intent.effectiveFrom)
        checkPackInterval(intent, pack)
        val latest = conn.preparedQuery(
            """
            SELECT id,effective_from,scope_revision FROM resilience_regime_activations
            WHERE entity_id=$1 AND establishment_id=$2 AND arrangement_id=$3 AND regime_id=$4
            ORDER BY scope_revision DESC LIMIT 1
            """.trimIndent(),
        ).execute(scopeParams(intent.scope, intent.regimeId)).awaitSuspending().firstOrNull()
        if (latest != null && intent.effectiveFrom <= latest.getOffsetDateTime("effective_from").toInstant()) {
            throw Conflict("Activation must follow previous effective start")
        }
        records.rejectUncloseableOverlap(conn, intent)
        intent.rollbackOf?.let { records.validateRollback(conn, intent, it) }
    }

    private fun checkScopeRevision(intent: RegimeActivationIntent, current: Long) {
        if (intent.expectedScopeRevision != current) throw Conflict("Stale activation scope revision")
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun scopeParams(scope: EvaluationScope, regime: String): Tuple =
        Tuple.of(scope.entityId, scope.establishmentId, scope.arrangementId, regime)
}

private const val MAX_IDEMPOTENCY_KEY_LENGTH = 256

private fun checkActivationTiming(intent: RegimeActivationIntent, now: Instant) {
    if (intent.effectiveFrom < now) throw Conflict("Activation cannot be backdated")
}

private fun checkPackInterval(intent: RegimeActivationIntent, pack: PublishedRegimePack) {
    if (pack.effectiveUntil != null && (intent.effectiveUntil == null || intent.effectiveUntil > pack.effectiveUntil)) {
        throw Conflict("Activation cannot outlive signed pack")
    }
}
