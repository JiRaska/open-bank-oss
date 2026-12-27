// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.persistence

import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.governance.StaffIdentity
import com.openbank.operationalresilience.application.thirdparty.ArrangementAction
import com.openbank.operationalresilience.application.thirdparty.ArrangementStore
import com.openbank.operationalresilience.application.thirdparty.StoredArrangement
import com.openbank.operationalresilience.domain.thirdparty.ArrangementRevision
import com.openbank.operationalresilience.domain.thirdparty.ArrangementScope
import com.openbank.operationalresilience.domain.thirdparty.ArrangementState
import com.openbank.operationalresilience.domain.thirdparty.IntraGroupClassification
import com.openbank.operationalresilience.domain.thirdparty.OutsourcingClassification
import com.openbank.operationalresilience.domain.thirdparty.ServiceKind
import com.openbank.operationalresilience.domain.thirdparty.Validity
import com.openbank.operationalresilience.infrastructure.security.EntityGrantLookup
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.mutiny.coroutines.uni
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Row
import io.vertx.mutiny.sqlclient.SqlConnection
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import java.time.Clock
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
@ApplicationScoped
class PgArrangementStore(
    private val pool: PgPool,
    private val outbox: RegimeAuditOutbox,
    private val grants: EntityGrantLookup,
    private val clock: Clock,
) : ArrangementStore {
    override suspend fun find(scope: ArrangementScope, id: UUID, revision: Long): StoredArrangement? {
        val row = pool.preparedQuery(
            """SELECT r.*, a.row_version FROM resilience_arrangement_revisions r
            JOIN resilience_arrangements a ON a.id = r.arrangement_id
            WHERE r.entity_id = $1 AND r.establishment_id = $2 AND r.arrangement_id = $3 AND r.revision = $4
            """.trimIndent(),
        ).execute(Tuple.of(scope.entityId, scope.establishmentId, id, revision)).awaitSuspending().firstOrNull()
            ?: return null
        return StoredArrangement(toRevision(row, scope, id, revision), row.getLong("row_version"))
    }

    private fun toRevision(row: Row, scope: ArrangementScope, id: UUID, revision: Long) = ArrangementRevision(
        arrangementId = id, revision = revision, scope = scope,
        contractingEntityId = row.getString("contracting_entity_id"), providerId = row.getUUID("provider_id"),
        serviceDescription = row.getString(
            "service_description",
        ),
        serviceKind = ServiceKind.valueOf(row.getString("service_kind")),
        outsourcing = OutsourcingClassification.valueOf(row.getString("outsourcing")),
        intraGroup = IntraGroupClassification.valueOf(
            row.getString("intra_group"),
        ),
        ownerPersonId = row.getString("owner_person_id"),
        validity = Validity(
            row.getOffsetDateTime("effective_from").toInstant(),
            row.getOffsetDateTime("effective_until")?.toInstant(),
        ),
        evidenceReference = row.getString(
            "evidence_reference",
        ),
        state = ArrangementState.valueOf(row.getString("state")),
        submittedByPersonId = row.getString(
            "submitted_by_person_id",
        ),
        submittedAccount = row.getString("submitted_account"),
        approvedByPersonId = row.getString(
            "approved_by_person_id",
        ),
        approvedAccount = row.getString("approved_account"),
    )

    override suspend fun transition(
        scope: ArrangementScope,
        before: StoredArrangement,
        after: ArrangementRevision,
        actor: StaffIdentity,
        action: ArrangementAction,
    ): Boolean {
        require(before.revision.scope == scope)
        val expected = when (action) {
            ArrangementAction.SUBMIT -> before.revision.submit(actor)
            ArrangementAction.APPROVE -> before.revision.approve(actor)
            ArrangementAction.ACTIVATE -> before.revision.activate(actor)
            ArrangementAction.TERMINATE -> before.revision.terminate(actor)
        }
        require(after == expected)
        return pool.withTransaction { connection ->
            uni(CoroutineScope(Dispatchers.Unconfined)) {
                updateAndAudit(connection, scope, before, after, actor, action)
            }
        }.awaitSuspending()
    }

    private suspend fun updateAndAudit(
        connection: SqlConnection,
        scope: ArrangementScope,
        before: StoredArrangement,
        after: ArrangementRevision,
        actor: StaffIdentity,
        action: ArrangementAction,
    ): Boolean {
        val grantId = grants.requireGranted(connection, actor.person ?: throw AccessDenied(), scope.entityId)
        val updatedRoot = connection.preparedQuery(
            """UPDATE resilience_arrangements SET row_version = row_version + 1
            WHERE id = $1 AND entity_id = $2 AND establishment_id = $3 AND row_version = $4
            """.trimIndent(),
        ).execute(Tuple.of(after.arrangementId, scope.entityId, scope.establishmentId, before.rowVersion))
            .awaitSuspending().rowCount()
        if (updatedRoot != 1) return false
        val updatedRevision = connection.preparedQuery(
            """UPDATE resilience_arrangement_revisions
            SET state = $1, submitted_by_person_id = $2, submitted_account = $3,
                approved_by_person_id = $4, approved_account = $5
            WHERE arrangement_id = $6 AND revision = $7 AND entity_id = $8 AND establishment_id = $9 AND state = $10
            """.trimIndent(),
        ).execute(
            Tuple.tuple().addString(
                after.state.name,
            ).addString(after.submittedByPersonId).addString(after.submittedAccount)
                .addString(after.approvedByPersonId).addString(after.approvedAccount).addUUID(after.arrangementId)
                .addLong(
                    after.revision,
                ).addString(scope.entityId).addString(scope.establishmentId).addString(before.revision.state.name),
        ).awaitSuspending().rowCount()
        check(updatedRevision == 1) { "Arrangement revision changed concurrently" }
        outbox.append(
            connection,
            after.arrangementId,
            "arrangement.${action.name.lowercase()}",
            clock.instant(),
            actor,
            mapOf(
                "arrangementId" to after.arrangementId.toString(),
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
