// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp

import com.openbank.libs.persistence.outbox.OutboxEntry
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.libs.testing.outbox.OutboxDispatchConformanceIT
import com.openbank.mcp.application.McpToolCallFact
import com.openbank.mcp.infrastructure.telemetry.McpToolCallOutboxDispatcher
import com.openbank.mcp.infrastructure.telemetry.McpToolCallOutboxEntity
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.inject.Inject
import org.eclipse.microprofile.reactive.messaging.spi.Connector
import java.util.UUID

/** Fleet outbox conformance against the real telemetry dispatcher and reactive repository. */
@QuarkusTest
@TestProfile(McpToolCallOutboxConformanceIT.DispatchEnabledProfile::class)
@QuarkusTestResource(
    value = McpToolCallOutboxConformanceIT.InMemoryKafkaResource::class,
    restrictToAnnotatedClass = true,
)
@QuarkusTestResource(
    PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_mcp_tool_call_conformance_it")],
)
class McpToolCallOutboxConformanceIT : OutboxDispatchConformanceIT() {
    class DispatchEnabledProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.outbox.dispatch-enabled" to "true",
            // %test disables the outgoing channel; this suite needs it, in memory.
            "mp.messaging.outgoing.mcp-tool-call-out.enabled" to "true",
        )
    }

    class InMemoryKafkaResource : QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> =
            InMemoryConnector.switchOutgoingChannelsToInMemory("mcp-tool-call-out")

        override fun stop() = InMemoryConnector.clear()
    }

    @Inject
    lateinit var dispatcher: McpToolCallOutboxDispatcher

    @Inject
    @Connector("smallrye-in-memory")
    override lateinit var connector: InMemoryConnector

    override val channelName = "mcp-tool-call-out"

    override fun eventType(suggested: String): String = McpToolCallFact.CE_TYPE

    override suspend fun seed(message: OutboxMessage) {
        Panache.withTransaction {
            Panache.getSession().chain { session ->
                session.createNativeQuery<Int>(
                    """INSERT INTO mcp_tool_call_outbox (event_id, aggregate_id, event_type, payload, synthetic)
                       VALUES (:eventId, :aggregateId, :eventType, :payload, :synthetic)""",
                ).setParameter("eventId", message.eventId)
                    .setParameter("aggregateId", message.aggregateId)
                    .setParameter("eventType", McpToolCallFact.CE_TYPE)
                    .setParameter("payload", message.payload)
                    .setParameter("synthetic", message.synthetic)
                    .executeUpdate()
            }
        }.awaitSuspending()
    }

    override suspend fun triggerDispatch() {
        dispatcher.dispatch()
    }

    override suspend fun findEntry(eventId: UUID): OutboxEntry? = Panache.withSession {
        Panache.getSession().chain { session ->
            session.createNativeQuery(
                "SELECT * FROM mcp_tool_call_outbox WHERE event_id = :eventId",
                McpToolCallOutboxEntity::class.java,
            ).setParameter("eventId", eventId).singleResultOrNull
        }
    }.awaitSuspending()?.toEntry()
}
