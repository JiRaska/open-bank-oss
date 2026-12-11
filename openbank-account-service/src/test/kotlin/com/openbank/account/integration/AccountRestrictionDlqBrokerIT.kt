// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.account.application.port.out.AccountRestrictionFailureStore
import com.openbank.account.application.usecase.AccountRestrictionStandingService
import com.openbank.account.infrastructure.kafka.KafkaAccountRestrictionCoverage
import com.openbank.account.integration.AccountRestrictionBrokerResource.Companion.DLQ
import com.openbank.account.integration.AccountRestrictionBrokerResource.Companion.TOPIC
import com.openbank.account.integration.AccountRestrictionBrokerResource.Companion.producer
import com.openbank.account.integration.AccountRestrictionBrokerResource.Companion.snapshot
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.util.Properties
import java.util.UUID
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@QuarkusTest
@TestProfile(AccountRestrictionDlqBrokerIT.IsolatedBrokerProfile::class)
class AccountRestrictionDlqBrokerIT {
    /**
     * Own Quarkus boot with ONLY this class's broker resource: the module's shared Postgres+Redpanda
     * resource is global, and a second `kafka.bootstrap.servers` in the same boot decides which broker
     * the connector binds to (and which one the seed reached). `@TestProfile` is per class, like
     * `AccountOutboxAtomicityIT`, so nothing here leaks into the other ITs.
     */
    class IsolatedBrokerProfile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true

        override fun testResources() = listOf(

            QuarkusTestProfile.TestResourceEntry(AccountRestrictionBrokerResource::class.java),

        )
    }

    @Inject
    lateinit var standingService: AccountRestrictionStandingService

    @Test
    fun `a connector DLQ record is nacked and a later success cannot bridge it`() {
        val bootstrap = ConfigProvider.getConfig().getValue("kafka.bootstrap.servers", String::class.java)
        val group = ConfigProvider.getConfig()
            .getValue("mp.messaging.incoming.restriction-snapshots-in.group.id", String::class.java)
        val failedId = UUID.randomUUID()
        val failedScope = UUID.randomUUID()
        KafkaConsumer<String, String>(
            Properties().apply {
                put("bootstrap.servers", bootstrap)
                put("group.id", "restriction-dlq-proof-${UUID.randomUUID()}")
                put("auto.offset.reset", "earliest")
                put("key.deserializer", "org.apache.kafka.common.serialization.StringDeserializer")
                put("value.deserializer", "org.apache.kafka.common.serialization.StringDeserializer")
            },
        ).use { deadLetters ->
            deadLetters.subscribe(listOf(DLQ))
            Admin.create(mapOf("bootstrap.servers" to bootstrap)).use { admin ->
                awaitAssigned(admin, group)
                producer(bootstrap).use { producer ->
                    val accepted = producer.send(
                        ProducerRecord(TOPIC, 0, failedId.toString(), snapshot(failedId, failedScope)),
                    ).get(30, TimeUnit.SECONDS)
                    awaitCommitted(admin, group, TopicPartition(TOPIC, accepted.partition()), accepted.offset() + 1)

                    val conflicting = producer.send(
                        ProducerRecord(TOPIC, 0, failedId.toString(), snapshot(failedId, failedScope, release = true)),
                    ).get(30, TimeUnit.SECONDS)
                    awaitDeadLetter(deadLetters, failedId.toString())
                    awaitCommitted(
                        admin,
                        group,
                        TopicPartition(TOPIC, conflicting.partition()),
                        conflicting.offset() + 1,
                    )

                    val later = producer.send(
                        ProducerRecord(
                            TOPIC,
                            1,
                            UUID.randomUUID().toString(),
                            snapshot(UUID.randomUUID(), UUID.randomUUID()),
                        ),
                    ).get(30, TimeUnit.SECONDS)
                    awaitCommitted(admin, group, TopicPartition(TOPIC, later.partition()), later.offset() + 1)

                    val barrierFreeCoverage = KafkaAccountRestrictionCoverage(
                        ConfigProvider.getConfig(),
                        object : AccountRestrictionFailureStore {
                            override suspend fun record(topic: String, partition: Int, offset: Long) = Unit
                            override suspend fun hasFailures(): Boolean = false
                        },
                        Clock.systemUTC(),
                    )
                    val brokerVerifiedAt = VertxContextSupport.subscribeAndAwait {
                        uni(CoroutineScope(Dispatchers.Unconfined)) { barrierFreeCoverage.verifiedAt() }
                    }
                    assertThat(brokerVerifiedAt).isNotNull()
                    assertThat(standing().standing).isNull()
                }
            }
        }
    }

    private fun standing() = VertxContextSupport.subscribeAndAwait {
        uni(CoroutineScope(Dispatchers.Unconfined)) {
            standingService.standing(UUID.randomUUID(), UUID.randomUUID(), Duration.ofMinutes(5))
        }
    }

    private fun awaitDeadLetter(consumer: KafkaConsumer<String, String>, key: String) {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (System.nanoTime() < deadline) {
            consumer.poll(Duration.ofMillis(250)).forEach {
                if (it.key() == key) {
                    assertThat(it.headers().lastHeader("dead-letter-reason")).isNotNull
                    return
                }
            }
        }
        error("Expected a real connector dead letter for $key")
    }

    private fun awaitAssigned(admin: Admin, group: String) {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (System.nanoTime() < deadline) {
            val assigned = admin.describeConsumerGroups(listOf(group)).all().get(5, TimeUnit.SECONDS)[group]
                ?.members()?.flatMap { it.assignment().topicPartitions() }.orEmpty()
            if (assigned.map { it.partition() }.toSet() == setOf(0, 1)) return
            Thread.sleep(100)
        }
        error("Consumer group was not assigned both partitions")
    }

    private fun awaitCommitted(admin: Admin, group: String, partition: TopicPartition, offset: Long) {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (System.nanoTime() < deadline) {
            val committed = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata()
                .get(5, TimeUnit.SECONDS)[partition]
            if (committed != null && committed.offset() >= offset) return
            Thread.sleep(100)
        }
        error("Consumer group did not acknowledge $partition offset $offset")
    }
}
