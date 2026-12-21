// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import com.openbank.operationalresilience.application.RecordedRegimeEvaluation
import com.openbank.operationalresilience.domain.Applicability
import com.openbank.operationalresilience.domain.ApplicabilityReason
import com.openbank.operationalresilience.domain.EvaluationScope
import com.openbank.operationalresilience.domain.RegimeOutcome
import com.openbank.operationalresilience.domain.RequirementConflict
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimeEvaluationStore
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.vertx.mutiny.pgclient.PgPool
import jakarta.inject.Inject
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(RegimePostgresTestResource::class, restrictToAnnotatedClass = true)
class PgRegimeEvaluationStoreIT {
    @Inject
    lateinit var store: PgRegimeEvaluationStore

    @Inject
    lateinit var pool: PgPool

    @Test
    fun `concurrent retries retain one immutable record and reads enforce full scope`(): Unit = runBlocking {
        val scope = EvaluationScope("entity-${UUID.randomUUID()}", "establishment-1", "arrangement-1")
        seedEntityGrant(pool, "staff-test", scope.entityId)
        val snapshot = "snapshot-1"
        val asOf = Instant.parse("2030-07-01T00:00:00Z")
        val outcome = RegimeOutcome(
            "synthetic-regime",
            snapshot,
            asOf,
            Applicability.APPLICABLE,
            ApplicabilityReason.MATCHED_SCOPE,
            applicableRequirementIds = listOf("synthetic-regime.review"),
            requirementConflicts = listOf(RequirementConflict("synthetic-regime.review", "synthetic-other.review")),
        )
        val other = outcome.copy(
            regimeId = "synthetic-other",
            applicableRequirementIds = listOf("synthetic-other.review"),
            requirementConflicts = emptyList(),
        )
        val first = RecordedRegimeEvaluation(UUID.randomUUID(), scope, snapshot, asOf, listOf(outcome, other))
        val second = first.copy(id = UUID.randomUUID())
        val results = listOf(first, second).map { record ->
            async { store.appendOrFind(record, "staff-test") }
        }.awaitAll()
        val retained = results.first()
        assertEquals(retained, results.last())
        assertEquals(retained, store.findBySnapshot(scope, snapshot))
        assertEquals(retained, store.find(scope, retained.id))
        assertNull(store.find(scope.copy(entityId = "other"), retained.id))
        assertNull(store.findBySnapshot(scope.copy(arrangementId = "other"), snapshot))
    }

    @Test
    fun `bounded keyset pages isolate entity establishment and arrangement`(): Unit = runBlocking {
        val scope = EvaluationScope("entity-${UUID.randomUUID()}", "establishment-1", "arrangement-1")
        val otherScope = scope.copy(arrangementId = "other")
        seedEntityGrant(pool, "staff-test", scope.entityId)
        val at = Instant.parse("2030-07-01T00:00:00Z")
        val first = store.appendOrFind(
            RecordedRegimeEvaluation(UUID.randomUUID(), scope, "first", at, emptyList()),
            "staff-test",
        )
        val second = store.appendOrFind(
            RecordedRegimeEvaluation(UUID.randomUUID(), scope, "second", at, emptyList()),
            "staff-test",
        )
        val other = store.appendOrFind(
            RecordedRegimeEvaluation(UUID.randomUUID(), otherScope, "other", at, emptyList()),
            "staff-test",
        )
        val page = store.list(scope, 1, null)
        assertEquals(listOf(second), page.items)
        assertEquals(second.id, page.nextCursor)
        val last = store.list(scope, 1, page.nextCursor)
        assertEquals(listOf(first), last.items)
        assertNull(last.nextCursor)
        assertEquals(emptyList<RecordedRegimeEvaluation>(), store.list(scope, 1, other.id).items)
    }
}
