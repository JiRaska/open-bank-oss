// SPDX-License-Identifier: Apache-2.0
package com.openbank.audit.it

import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.libs.testing.evidence.TestInfrastructureEvidence
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.NewTopic
import org.testcontainers.redpanda.RedpandaContainer
import org.testcontainers.utility.DockerImageName
import java.util.concurrent.TimeUnit

class AdminElevationKafkaTestResource : QuarkusTestResourceLifecycleManager {
    private val postgres = PostgresTestResource()
    private var broker: RedpandaContainer? = null

    override fun start(): Map<String, String> {
        val settings = postgres.start()
        try {
            val kafka = RedpandaContainer(
                DockerImageName.parse(REDPANDA_IMAGE)
                    .asCompatibleSubstituteFor("docker.redpanda.com/redpandadata/redpanda"),
            )
            broker = kafka
            kafka.start()
            TestInfrastructureEvidence.record("redpanda", REDPANDA_IMAGE, "started", RESOURCE_SCOPE_ID)
            Admin.create(mapOf("bootstrap.servers" to kafka.bootstrapServers)).use { admin ->
                admin.createTopics(
                    listOf(NewTopic(SOURCE_TOPIC, 1, 1), NewTopic(DLQ_TOPIC, 1, 1)) +
                        RETRY_TOPICS.map { NewTopic(it, 1, 1) },
                ).all().get(20, TimeUnit.SECONDS)
            }
            return settings + mapOf(
                "kafka.bootstrap.servers" to kafka.bootstrapServers,
                "mp.messaging.connector.smallrye-kafka.bootstrap.servers" to kafka.bootstrapServers,
                "mp.messaging.incoming.admin-elevation-audit-in.connector" to "smallrye-kafka",
                "mp.messaging.incoming.admin-elevation-audit-in.enabled" to "true",
                "mp.messaging.incoming.admin-elevation-audit-in.group.id" to GROUP_ID,
                "mp.messaging.incoming.admin-elevation-audit-in.auto.offset.reset" to "earliest",
                "mp.messaging.incoming.audit-events-in.enabled" to "false",
                "quarkus.kafka.devservices.enabled" to "false",
            )
        } catch (failure: Exception) {
            stop()
            throw failure
        }
    }

    override fun stop() {
        broker?.stop()
        if (broker != null) {
            TestInfrastructureEvidence.record("redpanda", REDPANDA_IMAGE, "stopped", RESOURCE_SCOPE_ID)
        }
        broker = null
        postgres.stop()
    }

    companion object {
        val RESOURCE_SCOPE_ID = Ids.randomId().toString()
        const val REDPANDA_IMAGE = "redpandadata/redpanda:v24.1.2"
        const val SOURCE_TOPIC = "openbank.legal.admin-elevation.audit-chain"
        const val GROUP_ID = "audit-service-admin-elevation-it"
        const val DLQ_TOPIC = "openbank.dlq.audit.admin-elevation-audit-in"
        val RETRY_TOPICS = listOf(10_000, 60_000, 600_000).map {
            "openbank.retry.audit.admin-elevation-audit-in_retry_$it"
        }
    }
}
