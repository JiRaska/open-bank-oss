// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.application.bia

import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.domain.error.NotFound
import com.openbank.operationalresilience.domain.bia.AssessmentState
import com.openbank.operationalresilience.domain.bia.BusinessImpactAssessment
import com.openbank.operationalresilience.domain.bia.ImpactAtDuration
import com.openbank.operationalresilience.domain.bia.RecoveryTargets
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class AssessmentWorkflowTest {
    private val scope = AssessmentScope("bank", "branch")
    private val maker = AssessmentPrincipal("maker-account", "maker-person", false)
    private val checker = AssessmentPrincipal("checker-account", "checker-person", true)
    private val now = Instant.parse("2026-01-01T00:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private fun draft() = BusinessImpactAssessment(
        id = "bia", functionId = "function", entityId = "bank", establishmentId = "branch", revision = 1,
        ownerId = "owner", state = AssessmentState.DRAFT,
        impactCurve = listOf(ImpactAtDuration(Duration.ofHours(1), "unknown", "delay", "unknown", "delay", "unknown")),
        targets = RecoveryTargets(Duration.ofHours(8), Duration.ofHours(4), null, "essential service"),
        assumptions = "staff available", sourceGraphVersion = "graph-1",
    )

    private class MemoryStore(var record: StoredAssessment?) : AssessmentStore {
        var writes = 0
        var reject = false
        override suspend fun find(scope: AssessmentScope, id: String, revision: Long) = record
        override suspend fun transition(
            scope: AssessmentScope,
            before: StoredAssessment,
            after: BusinessImpactAssessment,
            actor: AssessmentPrincipal,
            action: AssessmentAction,
        ): Boolean {
            if (reject) return false
            writes++
            record = StoredAssessment(after, before.rowVersion + 1)
            return true
        }
    }

    private fun workflow(store: MemoryStore, permitted: Boolean = true) = AssessmentWorkflow(
        store,
        object : AssessmentAuthorization {
            override suspend fun permits(
                principal: AssessmentPrincipal,
                action: AssessmentAction,
                scope: AssessmentScope,
            ) = permitted
        },
        clock,
    )

    @Test
    fun `submit and approve preserve maker checker and exact revision`(): Unit = runBlocking {
        val store = MemoryStore(StoredAssessment(draft(), 0))
        val workflow = workflow(store)
        assertEquals(AssessmentState.SUBMITTED, workflow.submit(maker, scope, "bia", 1, 0).state)
        val approved = workflow.approve(checker, scope, "bia", 1, 1)
        assertEquals(AssessmentState.APPROVED, approved.state)
        assertEquals(now, approved.approvedAt)
        assertEquals(2, store.writes)
    }

    @Test
    fun `denied and out of scope transitions never write`(): Unit = runBlocking {
        val store = MemoryStore(StoredAssessment(draft(), 0))
        assertThrows(AccessDenied::class.java) {
            runBlocking { workflow(store, false).submit(maker, scope, "bia", 1, 0) }
        }
        assertThrows(NotFound::class.java) {
            runBlocking { workflow(store).submit(maker, AssessmentScope("other", "branch"), "bia", 1, 0) }
        }
        assertEquals(0, store.writes)
    }

    @Test
    fun `stale versions and lost compare and swap reject the transition`(): Unit = runBlocking {
        val store = MemoryStore(StoredAssessment(draft(), 2))
        assertThrows(Conflict::class.java) {
            runBlocking { workflow(store).submit(maker, scope, "bia", 1, 1) }
        }
        store.reject = true
        assertThrows(Conflict::class.java) {
            runBlocking { workflow(store).submit(maker, scope, "bia", 1, 2) }
        }
        assertEquals(0, store.writes)
    }

    @Test
    fun `maker cannot approve own submission`(): Unit = runBlocking {
        val store = MemoryStore(StoredAssessment(draft().submit(maker), 1))
        assertThrows(Conflict::class.java) {
            runBlocking {
                workflow(store).approve(maker.copy(account = "maker-alias", strongAuth = true), scope, "bia", 1, 1)
            }
        }
        assertEquals(0, store.writes)
    }
}
