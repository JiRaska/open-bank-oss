// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.persistence

import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.Conflict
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
import java.time.Clock
import java.time.Duration
import java.time.ZoneOffset
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
@ApplicationScoped
class PgAssessmentStore(
    private val pool: PgPool,
    private val outbox: RegimeAuditOutbox,
    private val grants: EntityGrantLookup,
    private val clock: Clock,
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
                submittedBy = row.getString("submitted_by"), submittedAccount = row.getString("submitted_account"),
                approvedBy = row.getString("approved_by"), approvedAccount = row.getString("approved_account"),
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
            AssessmentAction.SUBMIT -> before.assessment.submit(actor)
            AssessmentAction.APPROVE -> before.assessment.approve(actor, requireNotNull(after.approvedAt))
        }
        require(after == expected) { "Transition must match the authenticated actor and previous revision" }
        return pool.withTransaction { connection ->
            uni(CoroutineScope(Dispatchers.Unconfined)) {
                updateAndPublish(connection, scope, before, after, actor, action)
            }
        }.awaitSuspending()
    }

    /**
     * A late approval must not replace newer approved content. Revisions order one assessment;
     * across assessments of the same function the immutable creation time does.
     */
    private suspend fun rejectStaleCandidate(
        connection: SqlConnection,
        scope: AssessmentScope,
        candidate: BusinessImpactAssessment,
    ) {
        val newer = connection.preparedQuery(
            """
            SELECT 1 FROM resilience_bia_revisions approved
            JOIN resilience_bia_revisions candidate ON candidate.assessment_id = $4 AND candidate.revision = $5
            WHERE approved.function_id = $1 AND approved.entity_id = $2 AND approved.establishment_id = $3
              AND approved.state = 'APPROVED'
              AND CASE WHEN approved.assessment_id = candidate.assessment_id
                       THEN approved.revision > candidate.revision
                       ELSE approved.created_at > candidate.created_at
                  END
            """.trimIndent(),
        ).execute(
            Tuple.tuple().addUUID(UUID.fromString(candidate.functionId)).addString(scope.entityId)
                .addString(scope.establishmentId).addUUID(UUID.fromString(candidate.id)).addLong(candidate.revision),
        ).awaitSuspending().rowCount()
        if (newer > 0) throw Conflict("A newer assessment revision is already approved")
    }

    @Suppress("LongMethod") // One transaction keeps authorization, supersession, approval and audit together.
    private suspend fun updateAndPublish(
        connection: SqlConnection,
        scope: AssessmentScope,
        before: StoredAssessment,
        after: BusinessImpactAssessment,
        actor: AssessmentPrincipal,
        action: AssessmentAction,
    ): Boolean {
        val person = actor.person ?: throw AccessDenied()
        val grantId = grants.requireGranted(connection, person, scope.entityId)
        // Serialize approvals for the function, including the first approval where no prior row exists.
        if (action == AssessmentAction.APPROVE) {
            connection.preparedQuery(
                "SELECT id FROM resilience_business_functions WHERE id = $1 AND entity_id = $2 AND establishment_id = $3 FOR UPDATE",
            ).execute(
                Tuple.of(UUID.fromString(after.functionId), scope.entityId, scope.establishmentId),
            ).awaitSuspending()
            val candidate = connection.preparedQuery(
                "SELECT row_version, state FROM resilience_bia_revisions WHERE assessment_id = $1 AND revision = $2 FOR UPDATE",
            ).execute(Tuple.of(UUID.fromString(after.id), after.revision)).awaitSuspending().firstOrNull()
            if (candidate == null ||
                candidate.getLong("row_version") != before.rowVersion ||
                candidate.getString("state") != before.assessment.state.name
            ) {
                return false
            }
            rejectStaleCandidate(connection, scope, after)
            val previous = connection.preparedQuery(
                """
                UPDATE resilience_bia_revisions SET state = 'SUPERSEDED', row_version = row_version + 1
                WHERE function_id = $1 AND entity_id = $2 AND establishment_id = $3 AND state = 'APPROVED'
                RETURNING assessment_id, revision
                """.trimIndent(),
            ).execute(Tuple.of(UUID.fromString(after.functionId), scope.entityId, scope.establishmentId))
                .awaitSuspending().firstOrNull()
            if (previous != null) {
                outbox.append(
                    connection,
                    previous.getUUID("assessment_id"),
                    "bia.supersede",
                    requireNotNull(after.approvedAt),
                    actor,
                    mapOf(
                        "assessmentId" to previous.getUUID("assessment_id").toString(),
                        "revision" to previous.getLong("revision"),
                        "entityId" to scope.entityId,
                        "establishmentId" to scope.establishmentId,
                        "action" to "SUPERSEDE",
                        "replacementAssessmentId" to after.id,
                        "replacementRevision" to after.revision,
                    ),
                )
            }
        }
        val updated = connection.preparedQuery(
            """
            UPDATE resilience_bia_revisions
            SET state = $1, submitted_by = $2, submitted_account = $3, approved_by = $4, approved_account = $5,
                approved_at = $6, row_version = row_version + 1
            WHERE entity_id = $7 AND establishment_id = $8 AND assessment_id = $9 AND revision = $10
              AND row_version = $11 AND state = $12
            """.trimIndent(),
        ).execute(
            Tuple.tuple().addString(after.state.name).addString(after.submittedBy).addString(after.submittedAccount)
                .addString(after.approvedBy).addString(after.approvedAccount)
                .addOffsetDateTime(after.approvedAt?.atOffset(ZoneOffset.UTC)).addString(scope.entityId)
                .addString(scope.establishmentId).addUUID(UUID.fromString(after.id)).addLong(after.revision)
                .addLong(before.rowVersion).addString(before.assessment.state.name),
        ).awaitSuspending().rowCount()
        if (updated != 1) {
            // Approval may already have superseded the prior BIA; returning false would commit that
            // write and leave the function with no approved successor.
            check(action != AssessmentAction.APPROVE) { "BIA approval replacement did not persist" }
            return false
        }
        outbox.append(
            connection,
            UUID.fromString(after.id),
            "bia.${action.name.lowercase()}",
            after.approvedAt ?: clock.instant(),
            actor,
            mapOf(
                "assessmentId" to after.id,
                "revision" to after.revision,
                "entityId" to scope.entityId,
                "establishmentId" to scope.establishmentId,
                "action" to action.name,
            ),
        )
        grants.requireStillGranted(connection, grantId)
        return true
    }
}
