// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.governance.StaffIdentity
import com.openbank.libs.util.Hex
import com.openbank.operationalresilience.application.RecordedRegimeEvaluation
import com.openbank.operationalresilience.application.RegimeEvaluationPage
import com.openbank.operationalresilience.application.RegimeEvaluationService
import com.openbank.operationalresilience.application.RegimeEvaluationStore
import com.openbank.operationalresilience.domain.EvaluationScope
import com.openbank.operationalresilience.domain.RegimeOutcome
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Row
import io.vertx.mutiny.sqlclient.SqlConnection
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.security.MessageDigest
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

@ApplicationScoped
class PgRegimeEvaluationStore(
    private val pool: PgPool,
    private val mapper: ObjectMapper,
    private val transactions: RegimeGrantedTransaction,
    private val outbox: RegimeAuditOutbox,
) : RegimeEvaluationStore {
    override suspend fun appendOrFind(
        evaluation: RecordedRegimeEvaluation,
        actor: StaffIdentity,
    ): RecordedRegimeEvaluation {
        require(evaluation.asOf == evaluation.asOf.truncatedTo(ChronoUnit.MICROS)) {
            "evaluation as-of must fit database precision"
        }
        val scope = evaluation.scope
        val personId = actor.person ?: throw AccessDenied()
        require(actor.account.isNotBlank())
        return transactions.execute(personId, scope.entityId) { conn ->
            val inserted = conn.preparedQuery(
                """
            INSERT INTO resilience_regime_evaluations
                (id, entity_id, establishment_id, arrangement_id, snapshot_id, as_of, result_json, recorded_at)
            VALUES ($1, $2, $3, $4, $5, $6, $7, now())
            ON CONFLICT (entity_id, establishment_id, arrangement_id, snapshot_id) DO NOTHING
            RETURNING *
                """.trimIndent(),
            ).execute(
                Tuple.tuple()
                    .addUUID(evaluation.id)
                    .addString(scope.entityId)
                    .addString(scope.establishmentId)
                    .addString(scope.arrangementId)
                    .addString(evaluation.snapshotId)
                    .addOffsetDateTime(evaluation.asOf.atOffset(ZoneOffset.UTC))
                    .addString(mapper.writeValueAsString(evaluation.outcomes)),
            ).awaitSuspending().firstOrNull()
            if (inserted != null) {
                val retained = inserted.toEvaluation()
                auditEvaluation(conn, inserted, retained, actor)
                return@execute retained
            }
            checkNotNull(
                conn.preparedQuery(
                    """
            SELECT * FROM resilience_regime_evaluations
            WHERE entity_id=$1 AND establishment_id=$2 AND arrangement_id=$3 AND snapshot_id=$4
                    """.trimIndent(),
                ).execute(Tuple.of(scope.entityId, scope.establishmentId, scope.arrangementId, evaluation.snapshotId))
                    .awaitSuspending().firstOrNull()?.toEvaluation(),
            )
        }
    }

    private suspend fun auditEvaluation(
        connection: SqlConnection,
        row: Row,
        evaluation: RecordedRegimeEvaluation,
        actor: StaffIdentity,
    ) {
        outbox.append(
            connection,
            evaluation.id,
            "RegimeEvaluationRecorded",
            row.getOffsetDateTime("recorded_at").toInstant(),
            actor,
            mapOf(
                "evaluationId" to evaluation.id,
                "scope" to evaluation.scope,
                "snapshotId" to evaluation.snapshotId,
                "asOf" to evaluation.asOf,
                "resultHash" to
                    Hex.lower(
                        MessageDigest.getInstance(
                            "SHA-256",
                        ).digest(row.getString("result_json").toByteArray(Charsets.UTF_8)),
                    ),
                "outcomeCount" to evaluation.outcomes.size,
            ),
        )
    }

    override suspend fun find(scope: EvaluationScope, id: UUID): RecordedRegimeEvaluation? = pool.preparedQuery(
        """
        SELECT * FROM resilience_regime_evaluations
        WHERE entity_id = $1 AND establishment_id = $2 AND arrangement_id = $3 AND id = $4
        """.trimIndent(),
    ).execute(Tuple.of(scope.entityId, scope.establishmentId, scope.arrangementId, id))
        .awaitSuspending().firstOrNull()?.toEvaluation()

    override suspend fun findBySnapshot(scope: EvaluationScope, snapshotId: String): RecordedRegimeEvaluation? =
        pool.preparedQuery(
            """
        SELECT * FROM resilience_regime_evaluations
        WHERE entity_id = $1 AND establishment_id = $2 AND arrangement_id = $3 AND snapshot_id = $4
            """.trimIndent(),
        ).execute(Tuple.of(scope.entityId, scope.establishmentId, scope.arrangementId, snapshotId))
            .awaitSuspending().firstOrNull()?.toEvaluation()

    override suspend fun list(scope: EvaluationScope, limit: Int, after: UUID?): RegimeEvaluationPage {
        require(limit in 1..RegimeEvaluationService.MAX_PAGE_SIZE)
        val rows = pool.preparedQuery(
            """
            SELECT e.* FROM resilience_regime_evaluations e
            WHERE e.entity_id=$1 AND e.establishment_id=$2 AND e.arrangement_id=$3
              AND ($4::uuid IS NULL OR (e.recorded_at,e.id) < (
                  SELECT c.recorded_at,c.id FROM resilience_regime_evaluations c
                  WHERE c.entity_id=$1 AND c.establishment_id=$2 AND c.arrangement_id=$3 AND c.id=$4
              ))
            ORDER BY e.recorded_at DESC,e.id DESC LIMIT $5
            """.trimIndent(),
        ).execute(Tuple.of(scope.entityId, scope.establishmentId, scope.arrangementId, after, limit + 1))
            .awaitSuspending().map { it.toEvaluation() }
        val items = rows.take(limit)
        return RegimeEvaluationPage(items, items.lastOrNull()?.id?.takeIf { rows.size > limit })
    }

    private fun Row.toEvaluation(): RecordedRegimeEvaluation {
        val snapshotId = getString("snapshot_id")
        val asOf = getOffsetDateTime("as_of").toInstant()
        val outcomes = mapper.readValue<List<RegimeOutcome>>(getString("result_json"))
        check(outcomes.all { it.snapshotId == snapshotId && it.asOf == asOf }) {
            "stored regime outcomes do not match evaluation provenance"
        }
        return RecordedRegimeEvaluation(
            getUUID("id"),
            EvaluationScope(getString("entity_id"), getString("establishment_id"), getString("arrangement_id")),
            snapshotId,
            asOf,
            outcomes,
        )
    }
}
