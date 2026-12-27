// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.application.thirdparty

import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.domain.error.NotFound
import com.openbank.libs.governance.StaffIdentity
import com.openbank.operationalresilience.domain.thirdparty.ArrangementRevision
import com.openbank.operationalresilience.domain.thirdparty.ArrangementScope
import com.openbank.operationalresilience.domain.thirdparty.IntraGroupClassification
import com.openbank.operationalresilience.domain.thirdparty.OutsourcingClassification
import com.openbank.operationalresilience.domain.thirdparty.ServiceKind
import com.openbank.operationalresilience.domain.thirdparty.Validity
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class ArrangementWorkflowTest {
    private val scope = ArrangementScope("entity", "establishment")
    private val maker = StaffIdentity("maker", "person-1", false)
    private val id = UUID.randomUUID()
    private val draft = ArrangementRevision(
        id, 1, scope, "entity", UUID.randomUUID(), "service", ServiceKind.ICT,
        OutsourcingClassification.OUTSOURCING, IntraGroupClassification.EXTERNAL,
        "owner", Validity(Instant.parse("2026-01-01T00:00:00Z"), null), "evidence",
    )

    private class FakeStore(var value: StoredArrangement?, var accept: Boolean = true) : ArrangementStore {
        var writes = 0
        override suspend fun find(scope: ArrangementScope, id: UUID, revision: Long): StoredArrangement? = value
        override suspend fun transition(
            scope: ArrangementScope,
            before: StoredArrangement,
            after: ArrangementRevision,
            actor: StaffIdentity,
            action: ArrangementAction,
        ): Boolean {
            writes++
            return accept
        }
    }

    @Test
    fun `scope and authorization failures never write`() {
        val store = FakeStore(StoredArrangement(draft, 0))
        val deny = ArrangementWorkflow(store, ArrangementAuthorization { _, _, _ -> false })
        assertThrows(AccessDenied::class.java) {
            runBlocking { deny.transition(maker, scope, id, 1, 0, ArrangementAction.SUBMIT) }
        }
        val allow = ArrangementWorkflow(store, ArrangementAuthorization { _, _, _ -> true })
        assertThrows(NotFound::class.java) {
            runBlocking {
                allow.transition(maker, ArrangementScope("other", "establishment"), id, 1, 0, ArrangementAction.SUBMIT)
            }
        }
        assertEquals(0, store.writes)
    }

    @Test
    fun `concurrent changes are rejected before and during commit`() {
        val store = FakeStore(StoredArrangement(draft, 1), accept = false)
        val workflow = ArrangementWorkflow(store, ArrangementAuthorization { _, _, _ -> true })
        assertThrows(Conflict::class.java) {
            runBlocking { workflow.transition(maker, scope, id, 1, 0, ArrangementAction.SUBMIT) }
        }
        assertEquals(0, store.writes)
        assertThrows(Conflict::class.java) {
            runBlocking { workflow.transition(maker, scope, id, 1, 1, ArrangementAction.SUBMIT) }
        }
        assertEquals(1, store.writes)
    }
}
