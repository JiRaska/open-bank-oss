// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.it

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.libs.testing.evidence.TestInfrastructureEvidence
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.NewTopic
import org.testcontainers.redpanda.RedpandaContainer
import org.testcontainers.utility.DockerImageName
import java.util.concurrent.TimeUnit

class AuditKafkaTestResource : QuarkusTestResourceLifecycleManager {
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
            TestInfrastructureEvidence.record("redpanda", REDPANDA_IMAGE, "started")
            Admin.create(mapOf("bootstrap.servers" to kafka.bootstrapServers)).use { admin ->
                admin.createTopics(
                    listOf(
                        NewTopic(INPUT_TOPIC, 1, 1),
                        NewTopic(DLQ_TOPIC, 1, 1),
                        NewTopic(RESILIENCE_INPUT_TOPIC, 1, 1),
                        NewTopic(RESILIENCE_DLQ_TOPIC, 1, 1),
                    ) + RETRY_TOPICS.map { NewTopic(it, 1, 1) } +
                        RESILIENCE_RETRY_TOPICS.map { NewTopic(it, 1, 1) },
                )
                    .all().get(20, TimeUnit.SECONDS)
            }
            return settings + mapOf(
                "kafka.bootstrap.servers" to kafka.bootstrapServers,
                "mp.messaging.connector.smallrye-kafka.bootstrap.servers" to kafka.bootstrapServers,
                "mp.messaging.incoming.audit-events-in.connector" to "smallrye-kafka",
                "mp.messaging.incoming.audit-events-in.topics" to INPUT_TOPIC,
                "mp.messaging.incoming.audit-events-in.group.id" to "audit-ingestion-test",
                "mp.messaging.incoming.audit-events-in.auto.offset.reset" to "earliest",
                "mp.messaging.incoming.agent-audit-events-in.enabled" to "false",
                // Share this broker with ResilienceAuditKafkaIT so the 1g test JVM does not
                // boot a second Redpanda-backed Quarkus application for the same module.
                "mp.messaging.incoming.operational-resilience-events-in.enabled" to "true",
                "mp.messaging.incoming.operational-resilience-events-in.topic" to RESILIENCE_INPUT_TOPIC,
                "mp.messaging.incoming.operational-resilience-events-in.group.id" to "audit-resilience-it",
                "mp.messaging.incoming.operational-resilience-events-in.auto.offset.reset" to "earliest",
            )
        } catch (failure: Exception) {
            stop()
            throw failure
        }
    }

    override fun stop() {
        broker?.let {
            it.stop()
            TestInfrastructureEvidence.record("redpanda", REDPANDA_IMAGE, "stopped")
        }
        broker = null
        postgres.stop()
    }

    companion object {
        /** The delayed-retry-topic list from application.yaml; Redpanda here does not auto-create. */
        val RETRY_TOPICS = listOf(10_000, 60_000, 600_000).map {
            "openbank.retry.audit.%s_retry_%d".format("audit-events-in", it)
        }
        private const val REDPANDA_IMAGE = "redpandadata/redpanda:v24.1.2"
        const val INPUT_TOPIC = "openbank.audit.ingestion-test"
        const val DLQ_TOPIC = "openbank.dlq.audit.audit-events-in"
        const val RESILIENCE_INPUT_TOPIC = "openbank.operational-resilience.test"
        const val RESILIENCE_DLQ_TOPIC = "openbank.dlq.audit.operational-resilience-events-in"
        val RESILIENCE_RETRY_TOPICS = listOf(10_000, 60_000, 600_000).map {
            "openbank.retry.audit.operational-resilience-events-in_retry_$it"
        }
    }
}
