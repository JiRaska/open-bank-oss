// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import com.openbank.libs.governance.StaffIdentity
import com.openbank.operationalresilience.application.RecordedRegimeEvaluation
import com.openbank.operationalresilience.domain.Applicability
import com.openbank.operationalresilience.domain.ApplicabilityReason
import com.openbank.operationalresilience.domain.EvaluationScope
import com.openbank.operationalresilience.domain.RegimeOutcome
import com.openbank.operationalresilience.domain.RequirementConflict
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimeEvaluationStore
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.inject.Inject
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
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

    private val actor = StaffIdentity("staff-account", "staff-test", false)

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
            async { store.appendOrFind(record, actor) }
        }.awaitAll()
        val retained = results.first()
        assertEquals(retained, results.last())
        assertEquals(retained, store.findBySnapshot(scope, snapshot))
        assertEquals(retained, store.find(scope, retained.id))
        assertNull(store.find(scope.copy(entityId = "other"), retained.id))
        assertNull(store.findBySnapshot(scope.copy(arrangementId = "other"), snapshot))
        val events = pool.preparedQuery(
            "SELECT payload::json->>'actorPersonId' AS person,payload::json->>'actor' AS account," +
                "payload::json->>'occurredAt' AS occurred,payload::json->>'schemaVersion' AS version," +
                "payload::json->>'eventType' AS event_type,payload::json->>'aggregateId' AS aggregate," +
                "payload::json->>'resultHash' AS result_hash,payload::json->>'outcomeCount' AS outcome_count," +
                "encode(sha256(convert_to(e.result_json,'UTF8')),'hex') AS expected_hash " +
                "FROM operational_resilience_outbox o JOIN resilience_regime_evaluations e ON e.id=o.aggregate_id " +
                "WHERE aggregate_id=$1",
        ).execute(Tuple.of(retained.id)).awaitSuspending().toList()
        assertEquals(1, events.size)
        assertEquals("staff-test", events.single().getString("person"))
        assertEquals("staff-account", events.single().getString("account"))
        assertEquals("1", events.single().getString("version"))
        assertEquals("RegimeEvaluationRecorded", events.single().getString("event_type"))
        assertEquals(retained.id.toString(), events.single().getString("aggregate"))
        assertEquals("2", events.single().getString("outcome_count"))
        assertEquals(events.single().getString("expected_hash"), events.single().getString("result_hash"))
        assertTrue(Instant.parse(events.single().getString("occurred")).isAfter(Instant.EPOCH))
        assertEquals(retained, store.appendOrFind(first, actor))
        assertEquals(1L, eventCount(retained.id))
    }

    @Test
    fun `bounded keyset pages isolate entity establishment and arrangement`(): Unit = runBlocking {
        val scope = EvaluationScope("entity-${UUID.randomUUID()}", "establishment-1", "arrangement-1")
        val otherScope = scope.copy(arrangementId = "other")
        seedEntityGrant(pool, "staff-test", scope.entityId)
        val at = Instant.parse("2030-07-01T00:00:00Z")
        val first = store.appendOrFind(
            RecordedRegimeEvaluation(UUID.randomUUID(), scope, "first", at, emptyList()),
            actor,
        )
        val second = store.appendOrFind(
            RecordedRegimeEvaluation(UUID.randomUUID(), scope, "second", at, emptyList()),
            actor,
        )
        val other = store.appendOrFind(
            RecordedRegimeEvaluation(UUID.randomUUID(), otherScope, "other", at, emptyList()),
            actor,
        )
        val page = store.list(scope, 1, null)
        assertEquals(listOf(second), page.items)
        assertEquals(second.id, page.nextCursor)
        val last = store.list(scope, 1, page.nextCursor)
        assertEquals(listOf(first), last.items)
        assertNull(last.nextCursor)
        assertEquals(emptyList<RecordedRegimeEvaluation>(), store.list(scope, 1, other.id).items)
    }

    @Test
    fun `failed outbox insert rolls back evaluation and exact retry appends once`(): Unit = runBlocking {
        val scope = EvaluationScope("entity-${UUID.randomUUID()}", "establishment-1", "arrangement-1")
        seedEntityGrant(pool, "staff-test", scope.entityId)
        val evaluation = RecordedRegimeEvaluation(
            UUID.randomUUID(),
            scope,
            "atomic",
            Instant.parse("2030-07-01T00:00:00Z"),
            emptyList(),
        )
        pool.query(
            "ALTER TABLE operational_resilience_outbox ADD CONSTRAINT reject_test_evaluation " +
                "CHECK (event_type <> 'RegimeEvaluationRecorded' OR aggregate_id <> '${evaluation.id}'::uuid)",
        ).execute().awaitSuspending()
        try {
            assertThrows(RuntimeException::class.java) {
                runBlocking { store.appendOrFind(evaluation, actor) }
            }
            assertNull(store.find(scope, evaluation.id))
            assertEquals(0L, eventCount(evaluation.id))
        } finally {
            pool.query("ALTER TABLE operational_resilience_outbox DROP CONSTRAINT reject_test_evaluation")
                .execute().awaitSuspending()
        }
        assertEquals(evaluation, store.appendOrFind(evaluation, actor))
        assertEquals(evaluation, store.appendOrFind(evaluation.copy(id = UUID.randomUUID()), actor))
        assertEquals(1L, eventCount(evaluation.id))
    }

    private suspend fun eventCount(id: UUID): Long = pool.preparedQuery(
        "SELECT count(*) AS count FROM operational_resilience_outbox WHERE aggregate_id=$1",
    ).execute(Tuple.of(id)).awaitSuspending().first().getLong("count")
}
