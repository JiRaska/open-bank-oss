// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.operationalresilience.application.bia.AssessmentAction
import com.openbank.operationalresilience.application.bia.AssessmentPrincipal
import com.openbank.operationalresilience.application.bia.AssessmentScope
import com.openbank.operationalresilience.application.bia.AssessmentStore
import com.openbank.operationalresilience.application.bia.StoredAssessment
import com.openbank.operationalresilience.domain.bia.AssessmentState
import com.openbank.operationalresilience.domain.bia.BusinessImpactAssessment
import com.openbank.operationalresilience.domain.bia.ImpactAtDuration
import com.openbank.operationalresilience.domain.bia.RecoveryTargets
import com.openbank.operationalresilience.infrastructure.security.EntityGrantLookup
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.mutiny.coroutines.uni
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.SqlConnection
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import java.time.Duration
import java.time.ZoneOffset
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
@ApplicationScoped
class PgAssessmentStore(
    private val pool: PgPool,
    private val mapper: ObjectMapper,
    private val grants: EntityGrantLookup,
) : AssessmentStore {
    override suspend fun find(scope: AssessmentScope, id: String, revision: Long): StoredAssessment? {
        val assessmentId = UUID.fromString(id)
        val rows = pool.preparedQuery(
            """
            SELECT a.*, b.after_seconds, b.financial, b.customer, b.regulatory, b.operational, b.reputational
            FROM resilience_bia_revisions a
            LEFT JOIN resilience_bia_impact_bands b ON b.assessment_id = a.assessment_id AND b.revision = a.revision
            WHERE a.entity_id = $1 AND a.establishment_id = $2 AND a.assessment_id = $3 AND a.revision = $4
            ORDER BY b.after_seconds
            """.trimIndent(),
        ).execute(Tuple.of(scope.entityId, scope.establishmentId, assessmentId, revision)).awaitSuspending().toList()
        if (rows.isEmpty()) return null
        val row = rows.first()
        val impacts = rows.filter { it.getLong("after_seconds") != null }.map {
            ImpactAtDuration(
                Duration.ofSeconds(it.getLong("after_seconds")),
                it.getString("financial"),
                it.getString("customer"),
                it.getString("regulatory"),
                it.getString("operational"),
                it.getString("reputational"),
            )
        }
        val maxDisruption = row.getLong("max_disruption_seconds")
        val recoveryTime = row.getLong("recovery_time_seconds")
        val targets = if (maxDisruption == null || recoveryTime == null) {
            null
        } else {
            RecoveryTargets(
                Duration.ofSeconds(maxDisruption),
                Duration.ofSeconds(recoveryTime),
                row.getLong("recovery_point_seconds")?.let(Duration::ofSeconds),
                row.getString("minimum_service"),
            )
        }
        return StoredAssessment(
            BusinessImpactAssessment(
                id = id, functionId = row.getUUID("function_id").toString(), entityId = scope.entityId,
                establishmentId = scope.establishmentId, revision = revision, ownerId = row.getString("owner_id"),
                state = AssessmentState.valueOf(row.getString("state")), impactCurve = impacts, targets = targets,
                assumptions = row.getString("assumptions") ?: "", sourceGraphVersion = row.getString("graph_version"),
                submittedBy = row.getString("submitted_by"), approvedBy = row.getString("approved_by"),
                approvedAt = row.getOffsetDateTime("approved_at")?.toInstant(),
            ),
            row.getLong("row_version"),
        )
    }

    override suspend fun transition(
        scope: AssessmentScope,
        before: StoredAssessment,
        after: BusinessImpactAssessment,
        actor: AssessmentPrincipal,
        action: AssessmentAction,
    ): Boolean {
        require(
            before.assessment.entityId == scope.entityId && before.assessment.establishmentId == scope.establishmentId,
        )
        val expected = when (action) {
            AssessmentAction.SUBMIT -> before.assessment.submit(actor.subject)
            AssessmentAction.APPROVE -> before.assessment.approve(actor.subject, requireNotNull(after.approvedAt))
        }
        require(after == expected) { "Transition must match the authenticated actor and previous revision" }
        return pool.withTransaction { connection ->
            uni(CoroutineScope(Dispatchers.Unconfined)) {
                updateAndPublish(connection, scope, before, after, actor, action)
            }
        }.awaitSuspending()
    }

    private suspend fun updateAndPublish(
        connection: SqlConnection,
        scope: AssessmentScope,
        before: StoredAssessment,
        after: BusinessImpactAssessment,
        actor: AssessmentPrincipal,
        action: AssessmentAction,
    ): Boolean {
        val grantId = grants.requireGranted(connection, actor.subject, scope.entityId)
        val updated = connection.preparedQuery(
            """
            UPDATE resilience_bia_revisions
            SET state = $1, submitted_by = $2, approved_by = $3, approved_at = $4, row_version = row_version + 1
            WHERE entity_id = $5 AND establishment_id = $6 AND assessment_id = $7 AND revision = $8
              AND row_version = $9 AND state = $10
            """.trimIndent(),
        ).execute(
            Tuple.tuple().addString(after.state.name).addString(after.submittedBy).addString(after.approvedBy)
                .addOffsetDateTime(after.approvedAt?.atOffset(ZoneOffset.UTC)).addString(scope.entityId)
                .addString(scope.establishmentId).addUUID(UUID.fromString(after.id)).addLong(after.revision)
                .addLong(before.rowVersion).addString(before.assessment.state.name),
        ).awaitSuspending().rowCount()
        if (updated != 1) return false
        val eventId = UUID.randomUUID()
        val payload = mapper.writeValueAsString(
            mapOf(
                "eventId" to eventId.toString(),
                "assessmentId" to after.id,
                "revision" to after.revision,
                "entityId" to scope.entityId,
                "establishmentId" to scope.establishmentId,
                "action" to action.name,
                "actor" to actor.subject,
            ),
        )
        connection.preparedQuery(
            """
            INSERT INTO operational_resilience_outbox
                (id, event_id, aggregate_id, event_type, payload, status, created_at, updated_at)
            VALUES (nextval('operational_resilience_outbox_seq'), $1, $2, $3, $4, 'PENDING', now(), now())
            """.trimIndent(),
        ).execute(Tuple.of(eventId, UUID.fromString(after.id), "bia.${action.name.lowercase()}", payload))
            .awaitSuspending()
        grants.requireStillGranted(connection, grantId)
        return true
    }
}
