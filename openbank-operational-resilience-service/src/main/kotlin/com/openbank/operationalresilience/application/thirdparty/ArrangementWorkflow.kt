// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.application.thirdparty

import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.domain.error.NotFound
import com.openbank.libs.governance.StaffIdentity
import com.openbank.operationalresilience.domain.thirdparty.ArrangementRevision
import com.openbank.operationalresilience.domain.thirdparty.ArrangementScope
import java.util.UUID

enum class ArrangementAction { SUBMIT, APPROVE, ACTIVATE, TERMINATE }

data class StoredArrangement(val revision: ArrangementRevision, val rowVersion: Long)

fun interface ArrangementAuthorization {
    suspend fun permits(actor: StaffIdentity, action: ArrangementAction, scope: ArrangementScope): Boolean
}

/**
 * A transition must recheck the entity grant under a database lock, compare the version,
 * and write the new state and audit event atomically. False denotes a stale revision.
 */
interface ArrangementStore {
    suspend fun find(scope: ArrangementScope, id: UUID, revision: Long): StoredArrangement?
    suspend fun transition(
        scope: ArrangementScope,
        before: StoredArrangement,
        after: ArrangementRevision,
        actor: StaffIdentity,
        action: ArrangementAction,
    ): Boolean
}

class ArrangementWorkflow(private val store: ArrangementStore, private val authorization: ArrangementAuthorization) {
    @Suppress("ThrowsCount") // Distinct authorization, absence and conflict errors are intentional.
    suspend fun transition(
        actor: StaffIdentity,
        scope: ArrangementScope,
        id: UUID,
        revision: Long,
        expectedVersion: Long,
        action: ArrangementAction,
    ): ArrangementRevision {
        require(revision > 0 && expectedVersion >= 0)
        if (actor.person == null || !authorization.permits(actor, action, scope)) throw AccessDenied()
        val current = store.find(scope, id, revision)?.takeIf {
            it.revision.scope == scope && it.revision.arrangementId == id && it.revision.revision == revision
        } ?: throw NotFound("Arrangement not found")
        if (current.rowVersion != expectedVersion) throw Conflict("Arrangement changed concurrently")
        val next = when (action) {
            ArrangementAction.SUBMIT -> current.revision.submit(actor)
            ArrangementAction.APPROVE -> current.revision.approve(actor)
            ArrangementAction.ACTIVATE -> current.revision.activate(actor)
            ArrangementAction.TERMINATE -> current.revision.terminate(actor)
        }
        if (!store.transition(scope, current, next, actor, action)) throw Conflict("Arrangement changed concurrently")
        return next
    }
}
