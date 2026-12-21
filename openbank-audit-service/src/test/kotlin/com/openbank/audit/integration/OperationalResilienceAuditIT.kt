// SPDX-License-Identifier: Apache-2.0
package com.openbank.audit.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.audit.application.OperationalResilienceAuditConsumer
import com.openbank.audit.infrastructure.persistence.AuditRepository
import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
class OperationalResilienceAuditIT {
    @Inject lateinit var consumer: OperationalResilienceAuditConsumer

    @Inject lateinit var repository: AuditRepository

    @Inject lateinit var mapper: ObjectMapper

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
