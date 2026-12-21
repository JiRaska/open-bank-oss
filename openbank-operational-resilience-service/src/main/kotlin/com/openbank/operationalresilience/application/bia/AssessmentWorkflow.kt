// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.application.bia

import com.openbank.operationalresilience.domain.bia.BusinessImpactAssessment
import java.time.Clock

/** Trusted identity is resolved by the authenticated adapter, never from a request body. */
data class AssessmentPrincipal(val subject: String) {
    init {
        require(subject.isNotBlank())
    }
}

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

class AssessmentNotFound : RuntimeException("Assessment not found")
class AssessmentForbidden : RuntimeException("Assessment access denied")
class AssessmentConflict : RuntimeException("Assessment changed concurrently")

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
        if (!authorization.permits(principal, action, scope)) throw AssessmentForbidden()
        val current = store.find(scope, id, revision) ?: throw AssessmentNotFound()
        val assessment = current.assessment
        if (assessment.id != id ||
            assessment.revision != revision ||
            assessment.entityId != scope.entityId ||
            assessment.establishmentId != scope.establishmentId
        ) {
            throw AssessmentNotFound()
        }
        if (current.rowVersion != expectedVersion) throw AssessmentConflict()
        val next = when (action) {
            AssessmentAction.SUBMIT -> assessment.submit(principal.subject)
            AssessmentAction.APPROVE -> assessment.approve(principal.subject, clock.instant())
        }
        if (!store.transition(scope, current, next, principal, action)) throw AssessmentConflict()
        return next
    }
}
