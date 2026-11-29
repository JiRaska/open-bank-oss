// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.

package com.openbank.flakytest.infrastructure.audit

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.audit.AuditEventPublisher
import com.openbank.libs.testing.containers.PostgresTestResource
import io.agroal.api.AgroalDataSource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.asUni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant

@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
class FlakyTestAuditOutboxIT {
    @Inject
    lateinit var publisher: AuditEventPublisher

    @Inject
    lateinit var outbox: FlakyTestAuditOutbox

    @Inject
    lateinit var dataSource: AgroalDataSource

    @Inject
    lateinit var objectMapper: ObjectMapper

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun onVertxContext(block: suspend () -> Unit) = VertxContextSupport.subscribeAndAwait {
        CoroutineScope(Dispatchers.Unconfined).async { block() }.asUni()
    }

    @Test
    fun `CDI publisher durably writes qualification evidence and a published row is not reclaimed`() {
        val event = AuditEvent(
            actorId = "flaky-test-hunter",
            actorType = "AI_AGENT",
            operation = "agent.github.pr_open",
            resourceType = "flaky_test_finding",
            resourceId = "finding-it",
            timestamp = Instant.parse("2026-11-28T19:00:00Z"),
            payload = mapOf(
                "policy_decision" to "ALLOW",
                "pr_base_ref" to "qualification/flaky-test-hunter",
                "pr_url" to "https://example.invalid/pr/1",
            ),
        )
        dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("DELETE FROM flakytest_audit_outbox") }
        }

        onVertxContext { publisher.publish(event) }

        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT payload, status, sent_at FROM flakytest_audit_outbox WHERE event_id = ?",
            ).use { query ->
                query.setObject(1, event.eventId)
                query.executeQuery().use { rows ->
                    assertThat(rows.next()).isTrue()
                    val payload = objectMapper.readTree(rows.getString("payload"))
                    assertThat(payload.get("policy_decision").asText()).isEqualTo("ALLOW")
                    assertThat(payload.get("pr_base_ref").asText()).isEqualTo("qualification/flaky-test-hunter")
                    assertThat(payload.get("pr_url").asText()).isEqualTo("https://example.invalid/pr/1")
                    assertThat(payload.get("sourceService").asText()).isEqualTo("flaky-test-hunter")
                    assertThat(payload.get("occurredAt").asText()).isEqualTo("2026-11-28T19:00:00Z")
                    assertThat(rows.getString("status")).isEqualTo("PENDING")
                    assertThat(rows.getTimestamp("sent_at")).isNull()
                    assertThat(rows.next()).isFalse()
                }
            }
        }

        onVertxContext {
            val claimed = outbox.claim(25)
            assertThat(claimed.map { it.eventId }).containsExactly(event.eventId)
            outbox.published(event.eventId)
            assertThat(outbox.claim(25)).isEmpty()
        }
    }
}
