// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.application.bia

import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.domain.error.NotFound
import com.openbank.libs.governance.StaffIdentity
import com.openbank.operationalresilience.domain.bia.BusinessImpactAssessment
import java.time.Clock

/** Person-bound identity comes from StaffIdentities.from on the verified JWT at the adapter. */
typealias AssessmentPrincipal = StaffIdentity

data class AssessmentScope(val entityId: String, val establishmentId: String) {
    init {
        require(entityId.isNotBlank() && establishmentId.isNotBlank())
    }
}

data class StoredAssessment(val assessment: BusinessImpactAssessment, val rowVersion: Long)

enum class AssessmentAction { SUBMIT, APPROVE }

interface AssessmentAuthorization {
    suspend fun permits(principal: AssessmentPrincipal, action: AssessmentAction, scope: AssessmentScope): Boolean
}

/**
 * Implementations must scope all reads and atomically compare rowVersion, save the transition,
 * and insert its audit event in one database transaction. A false result means a stale revision.
 */
interface AssessmentStore {
    suspend fun find(scope: AssessmentScope, id: String, revision: Long): StoredAssessment?
    suspend fun transition(
        scope: AssessmentScope,
        before: StoredAssessment,
        after: BusinessImpactAssessment,
        actor: AssessmentPrincipal,
        action: AssessmentAction,
    ): Boolean
}

/** Domain transitions are the same for API, scheduled workflows and other trusted callers. */
class AssessmentWorkflow(
    private val store: AssessmentStore,
    private val authorization: AssessmentAuthorization,
    private val clock: Clock,
) {
    suspend fun submit(
        principal: AssessmentPrincipal,
        scope: AssessmentScope,
        id: String,
        revision: Long,
        expectedVersion: Long,
    ): BusinessImpactAssessment = transition(principal, scope, id, revision, expectedVersion, AssessmentAction.SUBMIT)

    suspend fun approve(
        principal: AssessmentPrincipal,
        scope: AssessmentScope,
        id: String,
        revision: Long,
        expectedVersion: Long,
    ): BusinessImpactAssessment = transition(principal, scope, id, revision, expectedVersion, AssessmentAction.APPROVE)

    private suspend fun transition(
        principal: AssessmentPrincipal,
        scope: AssessmentScope,
        id: String,
        revision: Long,
        expectedVersion: Long,
        action: AssessmentAction,
    ): BusinessImpactAssessment {
        require(id.isNotBlank() && revision > 0 && expectedVersion >= 0)
        requireAuthorized(principal, action, scope)
        val current = findCurrent(scope, id, revision, expectedVersion)
        val assessment = current.assessment
        val next = when (action) {
            AssessmentAction.SUBMIT -> assessment.submit(principal)
            AssessmentAction.APPROVE -> assessment.approve(principal, clock.instant())
        }
        if (!store.transition(
                scope,
                current,
                next,
                principal,
                action,
            )
        ) {
            throw Conflict("Assessment changed concurrently")
        }
        return next
    }

    private suspend fun requireAuthorized(
        principal: AssessmentPrincipal,
        action: AssessmentAction,
        scope: AssessmentScope,
    ) {
        if (principal.person == null || !authorization.permits(principal, action, scope)) throw AccessDenied()
    }

    private suspend fun findCurrent(
        scope: AssessmentScope,
        id: String,
        revision: Long,
        expectedVersion: Long,
    ): StoredAssessment {
        val current = store.find(scope, id, revision)?.takeIf {
            it.assessment.id == id &&
                it.assessment.revision == revision &&
                matchesScope(it.assessment, scope)
        } ?: throw NotFound("Assessment not found")
        if (current.rowVersion != expectedVersion) throw Conflict("Assessment changed concurrently")
        return current
    }

    private fun matchesScope(assessment: BusinessImpactAssessment, scope: AssessmentScope): Boolean =
        assessment.entityId == scope.entityId && assessment.establishmentId == scope.establishmentId
}
