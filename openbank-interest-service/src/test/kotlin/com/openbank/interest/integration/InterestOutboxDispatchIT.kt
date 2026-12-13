// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.interest.integration

import com.openbank.interest.infrastructure.client.RecordOnlyTransactionClient
import com.openbank.interest.infrastructure.client.RecordOnlyTransactionRequest
import com.openbank.interest.infrastructure.outbox.InterestOutboxDispatcher
import com.openbank.interest.infrastructure.outbox.InterestRecordOnlyOutbox
import com.openbank.interest.infrastructure.persistence.entity.InterestOutboxEntity
import com.openbank.interest.infrastructure.persistence.repository.InterestOutboxRepositoryImpl
import com.openbank.libs.messaging.SyntheticTaintKafkaRail
import com.openbank.libs.persistence.outbox.OutboxKafkaHeaders
import com.openbank.libs.persistence.outbox.OutboxStatus
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.test.Mock
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.asUni
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.Message
import org.eclipse.microprofile.reactive.messaging.spi.Connector
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.jboss.resteasy.reactive.RestResponse
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import java.math.BigDecimal
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * End-to-end coverage of the reactive outbox dispatch chain (ADR-0050) that the pure-function
 * unit tests in [com.openbank.interest.infrastructure.outbox.InterestOutboxDispatchTest] cannot
 * reach: a real reactive Panache session drives [InterestOutboxDispatcher.dispatch]
 * against the dedicated IT Postgres, while the Kafka leg is swapped to the in-memory connector so
 * we can assert exactly what was produced.
 *
 * After ADR-0049 D3 migration the dispatcher extends [com.openbank.libs.persistence.outbox.AbstractOutboxDispatcher]
 * and the [InterestOutboxDispatcher.dispatch] method drives [dispatchScheduledBatch] when
 * `dispatchEnabled` is true. The IT drives [InterestOutboxDispatcher.dispatchScheduledBatch]
 * directly (the parent's protected method) so no environment gate is needed here.
 *
 * What this proves that the unit tests can't:
 *  - N1: the whole suspend chain runs on the event loop without the HR000068 worker-thread failure.
 *  - N2: the produced record's key is the aggregate id (per-aggregate ordering).
 *  - N3: `ce-id` / `idempotency-key` headers carry the event id; `ce-type` carries the event type.
 *  - The row transitions PENDING → SENT (attemptCount incremented, sentAt set) after a successful
 *    publish — i.e. the persistence side of the chain actually commits.
 *
 * The `@Scheduled` tick is disabled in the `%test` profile, so dispatch is driven explicitly here
 * and never races the assertions.
 */
@QuarkusTest
@QuarkusTestResource(InterestOutboxDispatchIT.InMemoryKafkaResource::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_interest_it")],
)
class InterestOutboxDispatchIT {

    class InMemoryKafkaResource : QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> =
            InMemoryConnector.switchOutgoingChannelsToInMemory("interest-events-out")

        override fun stop() = InMemoryConnector.clear()
    }

    @Inject
    lateinit var dispatcher: InterestOutboxDispatcher

    @Inject
    @RestClient
    lateinit var recordOnly: ScriptedRecordOnlyClient

    @Inject
    lateinit var repository: InterestOutboxRepositoryImpl

    @Inject
    @Connector("smallrye-in-memory")
    lateinit var connector: InMemoryConnector

    // Reactive Panache must run on a Vert.x duplicated context; the JUnit thread is not one, so
    // every DB interaction is driven through VertxContextSupport.subscribeAndAwait.
    private fun persistPending(
        eventId: UUID,
        aggregateId: UUID,
        eventType: String,
        payload: String,
        createdAt: Instant,
        synthetic: Boolean = false,
    ) {
        VertxContextSupport.subscribeAndAwait {
            Panache.withTransaction {
                val e = InterestOutboxEntity().apply {
                    this.eventId = eventId
                    this.aggregateId = aggregateId
                    this.eventType = eventType
                    this.payload = payload
                    this.status = OutboxStatus.PENDING.name
                    this.attemptCount = 0
                    this.createdAt = createdAt
                    this.synthetic = synthetic
                    this.updatedAt = createdAt
                }
                repository.persist(e)
            }
        }
    }

    private fun entityFor(eventId: UUID): InterestOutboxEntity? = VertxContextSupport.subscribeAndAwait {
        Panache.withSession { repository.find("eventId", eventId).firstResult() }
    }

    private fun headerValue(message: Message<String>, name: String): String {
        val md = message.getMetadata(OutgoingKafkaRecordMetadata::class.java).orElseThrow()
        return String(md.headers.lastHeader(name).value(), StandardCharsets.UTF_8)
    }

    private fun key(message: Message<String>): String =
        message.getMetadata(OutgoingKafkaRecordMetadata::class.java).orElseThrow().key as String

    @Test
    fun `dispatch publishes pending rows with N2 key plus N3 headers and marks them SENT`() {
        // Two events for the SAME aggregate so we can assert per-aggregate key stability (N2).
        val aggregateId = UUID.randomUUID()
        val firstId = UUID.randomUUID()
        val secondId = UUID.randomUUID()
        val eventType = "interest.accrual.posted.v1"
        persistPending(firstId, aggregateId, eventType, """{"seq":1}""", Instant.now())
        persistPending(secondId, aggregateId, eventType, """{"seq":2}""", Instant.now().plusMillis(1))

        // Drive the real reactive chain once on the Vert.x context and wait for it to complete.
        VertxContextSupport.subscribeAndAwait {
            CoroutineScope(Dispatchers.Unconfined).async { dispatcher.dispatchScheduledBatch() }.asUni()
        }

        val sink = connector.sink<String>("interest-events-out")

        @Suppress("UNCHECKED_CAST")
        val received: List<Message<String>> = sink.received().map { it as Message<String> }
        val mine = received.filter { msg ->
            headerValue(msg, OutboxKafkaHeaders.HEADER_EVENT_ID) in
                setOf(firstId.toString(), secondId.toString())
        }
        assertThat(mine).hasSize(2)

        // N2: every record for this aggregate is keyed by the aggregate id.
        assertThat(mine.map { key(it) }).containsOnly(aggregateId.toString())

        // N3: ce-id / idempotency-key carry the event id; ce-type carries the event type.
        val byEventId = mine.associateBy {
            headerValue(it, OutboxKafkaHeaders.HEADER_EVENT_ID)
        }
        mapOf(firstId to """{"seq":1}""", secondId to """{"seq":2}""").forEach { (id, payload) ->
            val produced = byEventId.getValue(id.toString())
            assertThat(headerValue(produced, OutboxKafkaHeaders.HEADER_IDEMPOTENCY_KEY))
                .isEqualTo(id.toString())
            assertThat(headerValue(produced, OutboxKafkaHeaders.HEADER_EVENT_TYPE))
                .isEqualTo(eventType)
            // NOT byte equality: KafkaInterestOutboxEventPublisher stamps `sourceService` so
            // audit-service records this module's own claim (AttributionSource.EVENT) rather than
            // deriving one from the topic name. The relay must still never lose or rewrite a
            // producer field, and must add nothing but attribution — two guarantees that byte
            // equality collapsed into one assertion.
            val mapper = ObjectMapper()
            val producedJson = mapper.readTree(produced.payload)
            val seededJson = mapper.readTree(payload)
            seededJson.properties().map { it.key }.forEach { field ->
                assertThat(producedJson.get(field)).isEqualTo(seededJson.get(field))
            }
            assertThat(producedJson.get("sourceService").asText()).isEqualTo("interest-service")
            val added = producedJson.properties().map { it.key }.asSequence().toSet() -
                seededJson.properties().map { it.key }.asSequence().toSet()
            assertThat(added).isEqualTo(setOf("sourceService"))
        }

        // Persistence side committed: both rows are now SENT with a stamped sentAt and one attempt.
        listOf(firstId, secondId).forEach { id ->
            val row = entityFor(id)
            assertThat(row).isNotNull
            assertThat(row!!.status).isEqualTo(OutboxStatus.SENT.name)
            assertThat(row.sentAt).isNotNull
            assertThat(row.attemptCount).isEqualTo(1)
            assertThat(row.lastError).isNull()
        }

        // Nothing left for a subsequent tick to pick up (PENDING+FAILED backlog is zero).
        val backlog = VertxContextSupport.subscribeAndAwait { repository.countProcessableUni() }
        assertThat(backlog).isZero()
    }

    @Test
    fun `record only commands call transaction service and conflicts reach DEAD immediately`() {
        val accepted = UUID.randomUUID()
        val conflict = UUID.randomUUID()
        mapOf(accepted to 201, conflict to 409).forEach { (eventId, status) ->
            val request = RecordOnlyTransactionRequest(
                transactionId = eventId,
                journalId = UUID.randomUUID(),
                accountId = UUID.randomUUID(),
                amount = BigDecimal("12.34"),
                currencyCode = "CZK",
                description = "Interest capitalization",
            )
            recordOnly.answers[eventId] = status
            persistPending(
                eventId,
                request.accountId,
                InterestRecordOnlyOutbox.EVENT_TYPE,
                ObjectMapper().writeValueAsString(request),
                Instant.now(),
                synthetic = eventId == accepted,
            )
        }

        VertxContextSupport.subscribeAndAwait {
            CoroutineScope(Dispatchers.Unconfined).async { dispatcher.dispatchScheduledBatch() }.asUni()
        }

        assertThat(recordOnly.requests[accepted]).hasSize(1)
        assertThat(recordOnly.requests[conflict]).hasSize(1)
        assertThat(recordOnly.synthetic[accepted]).isTrue()
        assertThat(recordOnly.synthetic[conflict]).isFalse()
        assertThat(entityFor(accepted)?.status).isEqualTo(OutboxStatus.SENT.name)
        assertThat(entityFor(conflict)?.status).isEqualTo(OutboxStatus.DEAD.name)
        assertThat(entityFor(conflict)?.attemptCount).isEqualTo(1)
    }
}

@Mock
@ApplicationScoped
@RestClient
class ScriptedRecordOnlyClient : RecordOnlyTransactionClient {
    val answers = ConcurrentHashMap<UUID, Int>()
    val synthetic = ConcurrentHashMap<UUID, Boolean>()
    val requests = ConcurrentHashMap<UUID, List<RecordOnlyTransactionRequest>>()

    override fun record(request: RecordOnlyTransactionRequest): Uni<RestResponse<Void>> {
        synthetic[request.transactionId] = SyntheticTaintKafkaRail.currentlyTainted()
        requests.merge(request.transactionId, listOf(request), { previous, next -> previous + next })
        return Uni.createFrom().item(RestResponse.status(answers.getValue(request.transactionId)))
    }
}
