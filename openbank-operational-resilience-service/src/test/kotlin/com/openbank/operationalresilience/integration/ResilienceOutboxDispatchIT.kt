// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import com.openbank.libs.persistence.outbox.OutboxEntry
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.libs.persistence.outbox.OutboxStatus
import com.openbank.libs.testing.evidence.TestInfrastructureEvidence
import com.openbank.libs.testing.outbox.OutboxDispatchConformanceIT
import com.openbank.operationalresilience.infrastructure.messaging.ResilienceOutboxDispatcher
import com.openbank.operationalresilience.infrastructure.persistence.ResilienceOutboxEntity
import com.openbank.operationalresilience.infrastructure.persistence.ResilienceOutboxRepository
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.inject.Inject
import org.eclipse.microprofile.reactive.messaging.spi.Connector
import org.testcontainers.containers.PostgreSQLContainer
import java.util.UUID

class ResiliencePostgresResource : QuarkusTestResourceLifecycleManager {
    private lateinit var postgres: PostgreSQLContainer<*>

    override fun start(): Map<String, String> {
        postgres = PostgreSQLContainer("postgres:18.6-alpine")
            .withDatabaseName("resilience")
            .withUsername("openbank")
            .withPassword("openbank")
        postgres.start()
        TestInfrastructureEvidence.record("postgres", "postgres:18.6-alpine", "started")
        return mapOf(
            "quarkus.datasource.reactive.url" to
                "postgresql://${postgres.host}:${postgres.firstMappedPort}/${postgres.databaseName}",
            "quarkus.datasource.jdbc.url" to postgres.jdbcUrl,
            "quarkus.datasource.username" to postgres.username,
            "quarkus.datasource.password" to postgres.password,
        )
    }

    override fun stop() {
        if (::postgres.isInitialized) {
            postgres.stop()
            TestInfrastructureEvidence.record("postgres", "postgres:18.6-alpine", "stopped")
        }
    }
}

class ResilienceKafkaResource : QuarkusTestResourceLifecycleManager {
    override fun start(): Map<String, String> =
        InMemoryConnector.switchOutgoingChannelsToInMemory("resilience-events-out")

    override fun stop() = InMemoryConnector.clear()
}

@QuarkusTest
@TestProfile(ResilienceOutboxDispatchIT.DispatchProfile::class)
@QuarkusTestResource(ResiliencePostgresResource::class)
@QuarkusTestResource(value = ResilienceKafkaResource::class, restrictToAnnotatedClass = true)
class ResilienceOutboxDispatchIT : OutboxDispatchConformanceIT() {
    class DispatchProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.oidc.enabled" to "false",
            "quarkus.scheduler.enabled" to "false",
            "openbank.outbox.dispatch-enabled" to "true",
        )
    }

    @Inject
    lateinit var dispatcher: ResilienceOutboxDispatcher

    @Inject
    lateinit var repository: ResilienceOutboxRepository

    @Inject
    @Connector("smallrye-in-memory")
    override lateinit var connector: InMemoryConnector
    override val channelName = "resilience-events-out"

    override suspend fun seed(message: OutboxMessage) {
        val entity = ResilienceOutboxEntity().apply {
            eventId = message.eventId
            aggregateId = message.aggregateId
            eventType = message.eventType
            payload = message.payload
            synthetic = message.synthetic
            status = OutboxStatus.PENDING.name
            createdAt = message.createdAt
            updatedAt = message.createdAt
        }
        Panache.withTransaction { repository.persist(entity) }.awaitSuspending()
    }

    override suspend fun triggerDispatch() = dispatcher.dispatch()

    override suspend fun findEntry(eventId: UUID): OutboxEntry? =
        Panache.withSession { repository.find("eventId", eventId).firstResult() }.awaitSuspending()?.toEntry()
}
