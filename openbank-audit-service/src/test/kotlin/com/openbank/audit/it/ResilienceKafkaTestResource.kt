// SPDX-License-Identifier: Apache-2.0
package com.openbank.audit.it

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.NewTopic
import java.util.concurrent.TimeUnit

class ResilienceKafkaTestResource : QuarkusTestResourceLifecycleManager {
    private val base = AuditKafkaTestResource()

    override fun start(): Map<String, String> {
        val config = base.start()
        try {
            Admin.create(mapOf("bootstrap.servers" to config.getValue("kafka.bootstrap.servers"))).use { admin ->
                admin.createTopics((listOf(INPUT, DLQ) + RETRIES).map { NewTopic(it, 1, 1) })
                    .all().get(20, TimeUnit.SECONDS)
            }
            return config + mapOf(
                "mp.messaging.incoming.audit-events-in.enabled" to "false",
                "mp.messaging.incoming.operational-resilience-events-in.enabled" to "true",
                "mp.messaging.incoming.operational-resilience-events-in.topic" to INPUT,
                "mp.messaging.incoming.operational-resilience-events-in.group.id" to "audit-resilience-it",
                "mp.messaging.incoming.operational-resilience-events-in.auto.offset.reset" to "earliest",
            )
        } catch (failure: Exception) {
            base.stop()
            throw failure
        }
    }

    override fun stop() = base.stop()

    companion object {
        const val INPUT = "openbank.operational-resilience.test"
        const val DLQ = "openbank.dlq.audit.operational-resilience-events-in"
        val RETRIES = listOf(10_000, 60_000, 600_000).map {
            "openbank.retry.audit.operational-resilience-events-in_retry_$it"
        }
    }
}
