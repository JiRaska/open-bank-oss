// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.config.TopicConfig
import java.time.Instant
import java.util.Properties
import java.util.UUID
import java.util.concurrent.TimeUnit

internal open class AccountRestrictionBrokerResource : QuarkusTestResourceLifecycleManager {
    private val delegate = PostgresRedpandaRedisTestResource()

    override fun start(): Map<String, String> {
        val config = delegate.start()
        val bootstrap = config.getValue("kafka.bootstrap.servers")
        Admin.create(mapOf("bootstrap.servers" to bootstrap)).use { admin ->
            runCatching { admin.deleteTopics(listOf(TOPIC, DLQ)).all().get(30, TimeUnit.SECONDS) }
            admin.createTopics(
                listOf(
                    NewTopic(TOPIC, 2, 1).configs(mapOf(TopicConfig.CLEANUP_POLICY_CONFIG to "compact")),
                    NewTopic(DLQ, 2, 1),
                ),
            ).all().get(30, TimeUnit.SECONDS)
        }
        seed(bootstrap)
        return config + mapOf(
            "mp.messaging.incoming.restriction-snapshots-in.group.id" to "account-restriction-it-${UUID.randomUUID()}",
            "mp.messaging.incoming.restriction-snapshots-in.auto.offset.reset" to "earliest",
        )
    }

    protected open fun seed(bootstrap: String) = Unit

    /**
     * The module also carries a shared Postgres+Redpanda resource, and each started resource returns its
     * own `kafka.bootstrap.servers`. Resources start in `order()` sequence and later maps win the merge, so
     * this one starts after the shared one: otherwise the application may bind to a broker that never
     * received the seeded snapshot (and to a consumer group that belongs to another resource).
     */
    override fun order(): Int = BROKER_RESOURCE_ORDER

    override fun stop() = delegate.stop()

    companion object {
        const val TOPIC = "openbank.restriction.snapshots"
        const val DLQ = "openbank.dlq.account.restriction-snapshots-in"
        private const val BROKER_RESOURCE_ORDER = 100

        fun producer(bootstrap: String) = KafkaProducer<String, String>(
            Properties().apply {
                put("bootstrap.servers", bootstrap)
                put("key.serializer", "org.apache.kafka.common.serialization.StringSerializer")
                put("value.serializer", "org.apache.kafka.common.serialization.StringSerializer")
                put("acks", "all")
            },
        )

        fun snapshot(id: UUID, scope: UUID, revision: Long = 1, release: Boolean = false): String =
            """{"schemaVersion":1,"restrictionId":"$id","revision":$revision,"source":"LEGAL","legalKind":"ENFORCEMENT","scope":{"type":"ACCOUNT","id":"$scope"},"disposition":"${if (release) "RELEASE" else "HOLD"}",${if (release) "" else "\"amount\":{\"type\":\"FULL\"},"}"tippingOff":"NONE","contentSha256":"${"a".repeat(
                64,
            )}","watermark":"${Instant.now()}"}"""
    }
}

internal class AccountRestrictionReplayResource : AccountRestrictionBrokerResource() {
    override fun seed(bootstrap: String) {
        producer(bootstrap).use { producer ->
            producer.send(ProducerRecord(TOPIC, 0, PRELOADED_ID.toString(), snapshot(PRELOADED_ID, PRELOADED_SCOPE)))
                .get(30, TimeUnit.SECONDS)
        }
    }

    companion object {
        val PRELOADED_ID: UUID = UUID.fromString("00000000-0000-4000-8000-000000000101")
        val PRELOADED_SCOPE: UUID = UUID.fromString("00000000-0000-4000-8000-000000000102")
    }
}
