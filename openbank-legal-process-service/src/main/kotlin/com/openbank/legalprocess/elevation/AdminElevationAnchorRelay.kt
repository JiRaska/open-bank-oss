// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.openbank.libs.observability.DomainMetrics
import io.quarkus.scheduler.Scheduled
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.reactive.messaging.Channel
import org.eclipse.microprofile.reactive.messaging.Emitter
import org.eclipse.microprofile.reactive.messaging.Message
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

internal data class PendingAdminElevationAnchor(val eventId: UUID, val seq: Long, val payload: String)
internal data class AdminElevationOutboxHealth(
    val pendingRows: Long,
    val oldestAgeSeconds: Long,
    val maximumAttempts: Long,
)

/** At-least-once delivery of the byte-identical atomic outbox payload; no JDBC across broker I/O. */
@ApplicationScoped
internal class AdminElevationAnchorRelay(
    private val dataSource: DataSource,
    @Channel("admin-elevation-audit-out") private val emitter: Emitter<String>,
    @ConfigProperty(name = "legal.admin-elevation.relay.enabled", defaultValue = "true")
    private val enabled: Boolean,
    domainMetrics: DomainMetrics,
    private val evidence: AdminElevationAnchorEvidenceMetrics,
) {
    private val liveness = domainMetrics.registerWorkflowLiveness(
        "legal-admin-elevation-anchor-relay",
        java.time.Duration.ofSeconds(1),
    )

    @Scheduled(
        identity = "legal-admin-elevation-anchor-relay",
        every = "\${legal.admin-elevation.relay.every:1s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    fun tick() {
        if (!enabled) return
        pending().forEach(::deliver)
        val health = refreshOutboxEvidence()
        if (health.pendingRows == 0L) liveness.recordSuccess()
    }

    private fun refreshOutboxEvidence(): AdminElevationOutboxHealth = dataSource.connection.use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery(
                """
                SELECT count(*) AS pending,
                  COALESCE(extract(epoch from now() - min(created_at)), 0) AS oldest_age,
                  COALESCE(max(attempt_count), 0) AS max_attempts
                FROM legal_admin_elevation_anchor_outbox WHERE delivered_at IS NULL
                """.trimIndent(),
            ).use { rows ->
                check(rows.next())
                AdminElevationOutboxHealth(
                    rows.getLong("pending"),
                    rows.getLong("oldest_age"),
                    rows.getLong("max_attempts"),
                )
            }
        }
    }.also { evidence.outbox(it.pendingRows, it.oldestAgeSeconds, it.maximumAttempts) }

    internal fun pending(): List<PendingAdminElevationAnchor> = dataSource.connection.use { db ->
        db.prepareStatement(
            """
            SELECT event_id, seq, payload FROM legal_admin_elevation_anchor_outbox
            WHERE delivered_at IS NULL ORDER BY seq LIMIT $PENDING_BATCH_SIZE
            """.trimIndent(),
        ).use { statement ->
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(
                            PendingAdminElevationAnchor(
                                rows.getObject("event_id", UUID::class.java),
                                rows.getLong("seq"),
                                rows.getString("payload"),
                            ),
                        )
                    }
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun deliver(row: PendingAdminElevationAnchor): Boolean = try {
        publish(row.payload)
        markDelivered(row.eventId)
        true
    } catch (failure: Exception) {
        evidence.deliveryFailed()
        recordFailure(row.eventId, failure.javaClass.simpleName)
        false
    }

    internal fun publish(payload: String) {
        val acknowledged = CompletableFuture<Void?>()
        val message = Message.of(payload)
            .addMetadata(OutgoingKafkaRecordMetadata.builder<String>().withKey(STREAM_KEY).build())
            .withAck {
                acknowledged.complete(null)
                CompletableFuture.completedFuture(null)
            }
            .withNack { failure ->
                acknowledged.completeExceptionally(failure)
                CompletableFuture.completedFuture(null)
            }
        emitter.send(message)
        acknowledged.get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    private fun markDelivered(eventId: UUID) = update(
        "UPDATE legal_admin_elevation_anchor_outbox SET delivered_at = ?, last_error = NULL WHERE event_id = ?",
        eventId,
        null,
    )

    private fun recordFailure(eventId: UUID, error: String) = update(
        """
        UPDATE legal_admin_elevation_anchor_outbox
        SET attempt_count = attempt_count + 1, last_error = ? WHERE event_id = ?
        """.trimIndent(),
        eventId,
        error,
    )

    private fun update(sql: String, eventId: UUID, error: String?) {
        dataSource.connection.use { db ->
            db.prepareStatement(sql).use {
                if (error == null) it.setTimestamp(1, Timestamp.from(Instant.now())) else it.setString(1, error)
                it.setObject(2, eventId)
                it.executeUpdate()
            }
        }
    }

    private companion object {
        const val STREAM_KEY = "legal-process-service"
        const val PENDING_BATCH_SIZE = 20
        const val SEND_TIMEOUT_SECONDS = 10L
    }
}
