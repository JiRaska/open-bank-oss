// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.governance.StaffIdentity
import com.openbank.libs.persistence.outbox.OutboxKafkaHeaders
import com.openbank.operationalresilience.application.RecordedRegimeEvaluation
import com.openbank.operationalresilience.domain.EvaluationScope
import com.openbank.operationalresilience.infrastructure.messaging.ResilienceOutboxDispatcher
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimeEvaluationStore
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.mutiny.coroutines.uni
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.eclipse.microprofile.reactive.messaging.spi.Connector
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

@QuarkusTest
@TestProfile(ResilienceOutboxDispatchIT.DispatchProfile::class)
@QuarkusTestResource(ResiliencePostgresResource::class, restrictToAnnotatedClass = true)
@QuarkusTestResource(ResilienceKafkaResource::class, restrictToAnnotatedClass = true)
class RegimeEvaluationDispatchIT {
    @Inject lateinit var store: PgRegimeEvaluationStore

    @Inject lateinit var dispatcher: ResilienceOutboxDispatcher

    @Inject lateinit var pool: PgPool

    @Inject lateinit var mapper: ObjectMapper

    @Inject
    @Connector("smallrye-in-memory")
    lateinit var connector: InMemoryConnector

    @Test
    fun `actual evaluation event dispatch preserves versioned payload and idempotent retry`() {
        val scope = EvaluationScope("entity-${UUID.randomUUID()}", "establishment", "arrangement")
        val evaluation = RecordedRegimeEvaluation(
            UUID.randomUUID(),
            scope,
            "synthetic-snapshot",
            Instant.parse("2030-01-01T00:00:00Z"),
            emptyList(),
        )
        val actor = StaffIdentity("synthetic-staff-account", "synthetic-staff-person", false)
        val before = onEventLoop {
            seedEntityGrant(pool, requireNotNull(actor.person), scope.entityId)
            store.appendOrFind(evaluation, actor)
            row(evaluation.id).getString("payload")
        }
        onEventLoop { dispatcher.dispatch() }
        val message = connector.sink<String>("resilience-events-out").received().single {
            mapper.readTree(it.payload).path("aggregateId").asText() == evaluation.id.toString()
        }
        assertEquals(mapper.readTree(before), mapper.readTree(message.payload))
        val json = mapper.readTree(message.payload)
        assertEquals(1, json.path("schemaVersion").intValue())
        assertEquals("RegimeEvaluationRecorded", json.path("eventType").asText())
        assertEquals("synthetic-staff-person", json.path("actorPersonId").asText())
        assertEquals(64, json.path("resultHash").asText().length)
        assertTrue(Instant.parse(json.path("occurredAt").asText()).isAfter(Instant.EPOCH))
        val metadata = message.getMetadata(OutgoingKafkaRecordMetadata::class.java).orElseThrow()
        assertEquals(evaluation.id.toString(), metadata.key)
        assertEquals(
            json.path("eventId").asText(),
            metadata.headers.lastHeader(OutboxKafkaHeaders.HEADER_EVENT_ID).value().decodeToString(),
        )
        assertEquals("SENT", onEventLoop { row(evaluation.id).getString("status") })
        onEventLoop {
            store.appendOrFind(evaluation.copy(id = UUID.randomUUID()), actor)
            dispatcher.dispatch()
        }
        assertEquals(
            1,
            connector.sink<String>("resilience-events-out").received().count {
                mapper.readTree(it.payload).path("aggregateId").asText() == evaluation.id.toString()
            },
        )
    }

    private suspend fun row(id: UUID): io.vertx.mutiny.sqlclient.Row = pool.preparedQuery(
        "SELECT payload,status FROM operational_resilience_outbox WHERE aggregate_id=$1",
    ).execute(Tuple.of(id)).awaitSuspending().first()

    private fun <T> onEventLoop(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { uni(CoroutineScope(Dispatchers.Unconfined)) { block() } }
}
