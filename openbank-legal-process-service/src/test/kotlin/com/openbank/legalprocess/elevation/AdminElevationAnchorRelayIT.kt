// SPDX-License-Identifier: Apache-2.0
package com.openbank.legalprocess.elevation

import com.openbank.legalprocess.LegalInboxDatabase
import com.openbank.libs.observability.DomainMetrics
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.enterprise.inject.Any
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.Emitter
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.time.Duration
import javax.sql.DataSource

@QuarkusTest
@TestProfile(AdminElevationAnchorRelayIT.Profile::class)
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process")],
)
class AdminElevationAnchorRelayIT {
    internal class Profile : QuarkusTestProfile {
        override fun getConfigOverrides() = mapOf("quarkus.scheduler.enabled" to "false")
    }

    @Inject lateinit var dataSource: DataSource

    @Inject internal lateinit var store: PostgresAdminElevationStore

    @Inject internal lateinit var relay: AdminElevationAnchorRelay

    @Inject internal lateinit var metrics: AdminElevationAnchorEvidenceMetrics

    @Inject lateinit var domainMetrics: DomainMetrics

    @Inject lateinit var registry: MeterRegistry

    @Inject @field:Any
    lateinit var connector: InMemoryConnector

    @BeforeEach
    fun reset() {
        dataSource.connection.use { db ->
            db.createStatement().use {
                it.execute("ALTER TABLE legal_admin_elevation_log DISABLE TRIGGER USER")
                it.execute("DELETE FROM legal_admin_elevation_anchor_outbox")
                it.execute("DELETE FROM legal_admin_elevation_log")
                it.execute("DELETE FROM legal_admin_elevation")
                it.execute("UPDATE legal_admin_elevation_chain_head SET last_seq = 0, last_hash = '${"0".repeat(64)}'")
                it.execute("ALTER TABLE legal_admin_elevation_log ENABLE TRIGGER USER")
            }
        }
        connector.sink<String>("admin-elevation-audit-out").clear()
    }

    @Test
    fun `real outbox relay publishes byte identical payload and marks delivered exactly once`() {
        store.request("relay-success", request(), requireApproval = false, ttl = Duration.ofMinutes(5))
        val before = pendingRows()
        val sink = connector.sink<String>("admin-elevation-audit-out")
        sink.clear()

        relay.tick()

        val sent = sink.received()
        assertThat(sent).hasSize(2)
        assertThat(sent.map { it.payload }).containsExactlyElementsOf(before.map { it.payload })
        sent.forEach {
            assertThat(it.getMetadata(OutgoingKafkaRecordMetadata::class.java).orElseThrow().key)
                .isEqualTo("legal-process-service")
        }
        before.forEach { assertThat(deliveredAt(it.eventId)).isNotNull() }
        assertThat(registry.get(OUTBOX_PENDING).gauge().value()).isEqualTo(0.0)

        relay.tick()
        assertThat(sink.received()).hasSize(2)
    }

    @Test
    fun `a broker nack leaves the row pending and cannot record healthy delivery`() {
        store.request("relay-failure", request(), requireApproval = false, ttl = Duration.ofMinutes(5))
        val before = pendingRows()
        val failing = AdminElevationAnchorRelay(
            dataSource,
            nackingEmitter(),
            true,
            domainMetrics,
            metrics,
        )
        val failuresBefore = registry.get(DELIVERY_FAILURES).counter().count()

        failing.tick()

        before.forEach {
            assertThat(deliveredAt(it.eventId)).isNull()
            assertThat(attemptCount(it.eventId)).isEqualTo(1)
        }
        assertThat(registry.get(DELIVERY_FAILURES).counter().count()).isEqualTo(failuresBefore + 2)
        assertThat(registry.get(OUTBOX_PENDING).gauge().value()).isGreaterThanOrEqualTo(1.0)
        assertThat(registry.get(OUTBOX_AGE).gauge().value()).isGreaterThanOrEqualTo(0.0)
    }

    private fun request() = ElevationRequest.validate(
        "Exercise the real external anchor outbox relay",
        "#18805",
        listOf("ROLE_LEGAL_OFFICER"),
        "READ",
    )

    private fun pendingRows(): List<PendingAdminElevationAnchor> = dataSource.connection.use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT event_id, seq, payload FROM legal_admin_elevation_anchor_outbox " +
                    "WHERE delivered_at IS NULL ORDER BY seq",
            ).use { rows ->
                buildList {
                    while (rows.next()) {
                        add(
                            PendingAdminElevationAnchor(
                                rows.getObject("event_id", java.util.UUID::class.java),
                                rows.getLong("seq"),
                                rows.getString("payload"),
                            ),
                        )
                    }
                }
            }
        }
    }.also { assertThat(it).hasSize(2) }

    private fun deliveredAt(eventId: java.util.UUID) = scalar(eventId, "delivered_at")
    private fun attemptCount(eventId: java.util.UUID) = (scalar(eventId, "attempt_count") as Number).toInt()

    private fun scalar(eventId: java.util.UUID, column: String): kotlin.Any? = dataSource.connection.use { db ->
        db.prepareStatement("SELECT $column FROM legal_admin_elevation_anchor_outbox WHERE event_id = ?").use {
            it.setObject(1, eventId)
            it.executeQuery().use { rows ->
                check(rows.next())
                rows.getObject(1)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun nackingEmitter(): Emitter<String> = Proxy.newProxyInstance(
        Emitter::class.java.classLoader,
        arrayOf(Emitter::class.java),
    ) { _, method, arguments ->
        if (method.name == "send") {
            val message = arguments!![0] as org.eclipse.microprofile.reactive.messaging.Message<String>
            message.nack(IllegalStateException("synthetic broker outage"))
            null as kotlin.Any?
        } else {
            throw UnsupportedOperationException(method.name)
        }
    } as Emitter<String>

    private data class PendingAdminElevationAnchor(val eventId: java.util.UUID, val seq: Long, val payload: String)

    private companion object {
        const val OUTBOX_PENDING = "openbank.legal.admin.elevation.anchor.outbox.pending"
        const val OUTBOX_AGE = "openbank.legal.admin.elevation.anchor.outbox.oldest.age.seconds"
        const val DELIVERY_FAILURES = "openbank.legal.admin.elevation.anchor.delivery.failures"
    }
}
