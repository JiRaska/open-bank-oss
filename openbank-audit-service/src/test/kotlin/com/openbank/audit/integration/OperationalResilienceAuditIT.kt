// SPDX-License-Identifier: Apache-2.0
package com.openbank.audit.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.audit.application.OperationalResilienceAuditConsumer
import com.openbank.audit.infrastructure.persistence.AuditRepository
import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.uni
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.enterprise.inject.Any
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@QuarkusTestResource(OperationalResilienceAuditIT.InMemoryChannel::class)
class OperationalResilienceAuditIT {
    class InMemoryChannel : QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> =
            InMemoryConnector.switchIncomingChannelsToInMemory("operational-resilience-events-in") +
                ("mp.messaging.incoming.operational-resilience-events-in.enabled" to "true")

        override fun stop() = InMemoryConnector.clear()
    }

    @Any
    @Inject lateinit var connector: InMemoryConnector

    @Inject lateinit var consumer: OperationalResilienceAuditConsumer

    @Inject lateinit var repository: AuditRepository

    @Inject lateinit var mapper: ObjectMapper

    @Test
    @Suppress("LongMethod") // One channel and deadline exercise all producer variants together.
    fun `BIA and regime evaluation messages reach the audit chain through the registered channel`() {
        val source = connector.source<String>("operational-resilience-events-in")
        source.runOnVertxContext(true)
        val assessmentId = UUID.randomUUID()
        val evaluationId = UUID.randomUUID()
        val proposalId = UUID.randomUUID()
        val arrangementId = UUID.randomUUID()
        val eventIds = List(4) { UUID.randomUUID() }
        fun envelope(eventId: UUID, aggregateId: UUID, type: String) = mapOf(
            "schemaVersion" to 1,
            "eventId" to eventId.toString(),
            "eventType" to type,
            "aggregateId" to aggregateId.toString(),
            "occurredAt" to "2026-01-01T00:00:00Z",
            "actor" to "synthetic-account",
            "actorPersonId" to "synthetic-person",
        )
        source.send(
            mapper.writeValueAsString(
                envelope(eventIds[3], arrangementId, "arrangement.activate") + mapOf(
                    "arrangementId" to arrangementId.toString(),
                    "revision" to 1,
                    "entityId" to "entity",
                    "establishmentId" to "establishment",
                    "action" to "ACTIVATE",
                ),
            ),
        )
        source.send(
            mapper.writeValueAsString(
                envelope(eventIds[0], assessmentId, "bia.submit") + mapOf(
                    "assessmentId" to assessmentId.toString(),
                    "revision" to 1,
                    "entityId" to "entity",
                    "establishmentId" to "establishment",
                    "action" to "SUBMIT",
                ),
            ),
        )
        source.send(
            mapper.writeValueAsString(
                envelope(eventIds[2], proposalId, "RegimeActivationProposed") + mapOf(
                    "proposal" to mapOf("revision" to 1, "proposal" to mapOf("id" to proposalId.toString())),
                ),
            ),
        )
        source.send(
            mapper.writeValueAsString(
                envelope(eventIds[1], evaluationId, "RegimeEvaluationRecorded") + mapOf(
                    "evaluationId" to evaluationId.toString(),
                    "scope" to
                        mapOf(
                            "entityId" to "entity",
                            "establishmentId" to "establishment",
                            "arrangementId" to "arrangement",
                        ),
                    "snapshotId" to "snapshot",
                    "asOf" to "2026-01-01T00:00:00Z",
                    "resultHash" to "a".repeat(64),
                    "outcomeCount" to 1,
                ),
            ),
        )
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20)
        while (System.nanoTime() < deadline) {
            if (listOf(evaluationId, assessmentId, proposalId, arrangementId).all { id ->
                    onEventLoop { repository.findByAggregateId(id.toString()) }.isNotEmpty()
                }
            ) {
                break
            }
            Thread.sleep(100)
        }
        assertThat(onEventLoop { repository.findByAggregateId(assessmentId.toString()) }.map { it.id })
            .containsExactly(eventIds[0])
        assertThat(onEventLoop { repository.findByAggregateId(evaluationId.toString()) }.map { it.id })
            .containsExactly(eventIds[1])
        assertThat(onEventLoop { repository.findByAggregateId(proposalId.toString()) }.map { it.id })
            .containsExactly(eventIds[2])
        assertThat(onEventLoop { repository.findByAggregateId(arrangementId.toString()) }.map { it.id })
            .containsExactly(eventIds[3])
        assertThat(onEventLoop { repository.verifyChain(fromEntryId = eventIds[0]) }.intact).isTrue()
    }

    @Test
    fun `audit event replay is idempotent and conflicting replay fails`() {
        val eventId = UUID.randomUUID()
        val grantId = UUID.randomUUID()
        val fields = mapOf(
            "schemaVersion" to 1,
            "eventId" to eventId.toString(),
            "eventType" to "entity-grant.approved",
            "aggregateId" to grantId.toString(),
            "grantId" to grantId.toString(),
            "occurredAt" to "2026-01-01T00:00:00Z",
            "actor" to "synthetic-account",
            "actorPersonId" to "synthetic-person",
        )
        val payload = mapper.writeValueAsString(fields)
        onEventLoop {
            consumer.persist(payload)
            consumer.persist(payload)
        }
        assertThat(onEventLoop { repository.findByAggregateId(grantId.toString()) }.map { it.id })
            .containsExactly(eventId)
        assertThat(onEventLoop { repository.verifyChain(fromEntryId = eventId) }.intact).isTrue()
        assertThatThrownBy {
            onEventLoop { consumer.persist(mapper.writeValueAsString(fields + ("actor" to "other-account"))) }
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    private fun <T> onEventLoop(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { uni(CoroutineScope(Dispatchers.Unconfined)) { block() } }
}
