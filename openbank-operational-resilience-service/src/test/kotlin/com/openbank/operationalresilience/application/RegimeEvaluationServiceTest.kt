// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.application

import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.NotFound
import com.openbank.libs.governance.StaffIdentity
import com.openbank.libs.governed.SignatureVerdict
import com.openbank.operationalresilience.domain.EvaluationScope
import com.openbank.operationalresilience.domain.RegimeActivation
import com.openbank.operationalresilience.domain.RegimeEvaluator
import com.openbank.operationalresilience.domain.ScopeSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class RegimeEvaluationServiceTest {
    private val scope = EvaluationScope("entity-1", "establishment-1", "arrangement-1")
    private val snapshot = ScopeSnapshot("snapshot-1", scope, Instant.parse("2030-07-01T00:00:00Z"), emptyMap())
    private val allow = object : RegimeEvaluationAuthorization {
        override suspend fun requireEvaluate(scope: EvaluationScope) =
            StaffIdentity("staff-account", "staff-test", false)

        override suspend fun requireRead(scope: EvaluationScope) = Unit
    }
    private val deny = object : RegimeEvaluationAuthorization {
        override suspend fun requireEvaluate(scope: EvaluationScope): StaffIdentity = throw AccessDenied()

        override suspend fun requireRead(scope: EvaluationScope): Unit = throw AccessDenied()
    }

    @Test
    fun `unauthorized actor cannot reach snapshot or result store`() {
        val service = service(deny, source = Source(null))
        assertThrows(AccessDenied::class.java) {
            runBlocking { service.evaluate(scope, snapshot.id) }
        }
        assertThrows(AccessDenied::class.java) {
            runBlocking { service.read(scope, UUID.randomUUID()) }
        }
        assertThrows(AccessDenied::class.java) {
            runBlocking { service.list(scope, 50, null) }
        }
    }

    @Test
    fun `mis-scoped source snapshot is rejected`() {
        val wrongScope = scope.copy(entityId = "other-entity")
        val service = service(allow, source = Source(snapshot.copy(scope = wrongScope)))
        assertThrows(NotFound::class.java) { runBlocking { service.evaluate(scope, snapshot.id) } }
    }

    @Test
    fun `historical evaluation is returned before querying current activation records`(): Unit = runBlocking {
        val id = UUID.randomUUID()
        val retained = RecordedRegimeEvaluation(id, scope, snapshot.id, snapshot.asOf, emptyList())
        val source = Source(snapshot)
        val store = object : RegimeEvaluationStore {
            override suspend fun appendOrFind(
                evaluation: RecordedRegimeEvaluation,
                actor: StaffIdentity,
            ): RecordedRegimeEvaluation = error("Historical result must not be rewritten")

            override suspend fun find(scope: EvaluationScope, id: UUID): RecordedRegimeEvaluation? = retained

            override suspend fun findBySnapshot(scope: EvaluationScope, snapshotId: String): RecordedRegimeEvaluation? =
                retained

            override suspend fun list(scope: EvaluationScope, limit: Int, after: UUID?): RegimeEvaluationPage =
                RegimeEvaluationPage(listOf(retained), null)
        }
        val service = service(allow, source, store)
        assertEquals(retained, service.evaluate(scope, snapshot.id))
        assertEquals(retained, service.read(scope, id))
        assertEquals(RegimeEvaluationPage(listOf(retained), null), service.list(scope, 50, null))
    }

    private fun service(
        authorization: RegimeEvaluationAuthorization,
        source: Source,
        store: RegimeEvaluationStore = object : RegimeEvaluationStore {
            override suspend fun appendOrFind(
                evaluation: RecordedRegimeEvaluation,
                actor: StaffIdentity,
            ): RecordedRegimeEvaluation = error("Unexpected write")

            override suspend fun find(scope: EvaluationScope, id: UUID): RecordedRegimeEvaluation? =
                error("Unexpected read")

            override suspend fun findBySnapshot(scope: EvaluationScope, snapshotId: String): RecordedRegimeEvaluation? =
                error("Unexpected read")

            override suspend fun list(scope: EvaluationScope, limit: Int, after: UUID?): RegimeEvaluationPage =
                error("Unexpected list")
        },
    ) = RegimeEvaluationService(authorization, source, store, RegimeEvaluator({ _, _ -> SignatureVerdict.VALID }))

    private class Source(private val retained: ScopeSnapshot?) : RegimeEvaluationSource {
        override suspend fun findSnapshot(scope: EvaluationScope, snapshotId: String): ScopeSnapshot? = retained

        override suspend fun candidateRegimes(snapshot: ScopeSnapshot): Set<String> = error("Unexpected regime query")

        override suspend fun activations(snapshot: ScopeSnapshot): List<RegimeActivation> =
            error("Unexpected activation query")
    }
}
