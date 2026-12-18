// SPDX-License-Identifier: Apache-2.0
package com.openbank.audit.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.audit.application.AdminElevationAnchorService
import com.openbank.audit.application.GENESIS_HASH
import com.openbank.audit.infrastructure.persistence.AuditRepository
import com.openbank.audit.infrastructure.persistence.PanacheAdminElevationWatermarkStore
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
class AdminElevationAnchorIT {
    @Inject lateinit var service: AdminElevationAnchorService

    @Inject lateinit var watermarks: PanacheAdminElevationWatermarkStore

    @Inject lateinit var repository: AuditRepository

    @Inject lateinit var mapper: ObjectMapper

    @Test
    fun `audit row and watermark commit atomically and monotonically`() {
        val aggregate = UUID.randomUUID()
        val first = commitment(aggregate, 1, GENESIS_HASH, "a".repeat(64))
        val second = commitment(aggregate, 2, "a".repeat(64), "b".repeat(64))

        onEventLoop {
            service.persist(first)
            service.persist(first)
            service.persist(second)
            // Kafka can redeliver a link that is no longer the head.
            service.persist(first)
        }

        assertThat(onEventLoop { watermarks.head("legal-process-service") }?.seq).isEqualTo(2)
        assertThat(onEventLoop { repository.findByAggregateId(aggregate.toString()) }).hasSize(2)
        assertThat(onEventLoop { repository.verifyChain() }.intact).isTrue()
        val conflictingRedelivery = mapper.readTree(first) as ObjectNode
        conflictingRedelivery.put("operation", "FORGED")
        assertThatThrownBy { onEventLoop { service.persist(mapper.writeValueAsString(conflictingRedelivery)) } }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            onEventLoop { service.persist(commitment(aggregate, 4, "b".repeat(64), "c".repeat(64))) }
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            onEventLoop { service.persist(commitment(aggregate, 2, "a".repeat(64), "z".repeat(64))) }
        }.isInstanceOf(IllegalArgumentException::class.java)
        val olderForks = listOf(
            commitment(aggregate, 1, GENESIS_HASH, "d".repeat(64)),
            // Same position and hash, but not the recorded event.
            commitment(aggregate, 1, GENESIS_HASH, "a".repeat(64)),
        )
        olderForks.forEach { fork ->
            assertThatThrownBy { onEventLoop { service.persist(fork) } }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessage("Admin elevation commitment is not an exact redelivery or the next chain link")
        }
        val forgedReplay = commitment(aggregate, 2, "c".repeat(64), "b".repeat(64))
        assertThatThrownBy { onEventLoop { service.persist(forgedReplay) } }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("Admin elevation commitment is not an exact redelivery or the next chain link")
        assertThat(onEventLoop { watermarks.head("legal-process-service") }?.hash).isEqualTo("b".repeat(64))
        assertThat(onEventLoop { repository.findByAggregateId(aggregate.toString()) }).hasSize(2)
    }

    private fun commitment(aggregate: UUID, seq: Long, previous: String, hash: String) = mapper.writeValueAsString(
        mapOf(
            "eventId" to UUID.randomUUID().toString(),
            "schemaVersion" to 1,
            "eventType" to "ADMIN_ELEVATION_AUDIT_COMMITTED",
            "aggregateType" to "LEGAL_ADMIN_ELEVATION",
            "aggregateId" to aggregate.toString(),
            "actorId" to "admin",
            "actorType" to "HUMAN",
            "sourceService" to "legal-process-service",
            "occurredAt" to "2026-01-01T00:00:00Z",
            "producer" to "legal-process-service",
            "seq" to seq,
            "prevHash" to previous,
            "hash" to hash,
            "operation" to "REQUESTED",
        ),
    )

    private fun <T> onEventLoop(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { uni(CoroutineScope(Dispatchers.Unconfined)) { block() } }
}
