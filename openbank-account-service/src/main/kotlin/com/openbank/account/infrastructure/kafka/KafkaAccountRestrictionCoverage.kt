// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.kafka

import com.openbank.account.application.port.out.AccountRestrictionCoverage
import com.openbank.account.application.port.out.AccountRestrictionFailureStore
import io.vertx.core.Vertx
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.clients.admin.TopicDescription
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.eclipse.microprofile.config.Config
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Instant
import java.util.concurrent.Callable

/** Consumed-offset coverage is linearized at the end-offset read; committed offsets are read first. */
@ApplicationScoped
class KafkaAccountRestrictionCoverage(
    private val config: Config,
    private val failures: AccountRestrictionFailureStore,
    private val clock: Clock,
) : AccountRestrictionCoverage {
    private val log = Logger.getLogger(KafkaAccountRestrictionCoverage::class.java)

    override suspend fun verifiedAt(): Instant? {
        if (hasFailures() != false) return null
        val context = Vertx.currentContext() ?: return null
        val covered = context.executeBlocking(
            Callable {
                runCatching {
                    val connection = adminConfig(config)
                    val group = config.getOptionalValue(GROUP_PROPERTY, String::class.java)
                        .orElse(DEFAULT_GROUP)
                    val topic = config.getOptionalValue(TOPIC_PROPERTY, String::class.java)
                        .orElse(DEFAULT_TOPIC)
                    Admin.create(connection).use { admin -> coversAllPartitions(admin, group, topic) }
                }.onFailure {
                    // Class name only: Kafka messages can carry broker addresses and key-store paths.
                    val cause = generateSequence(it) { error -> error.cause }.last()
                    log.warnf("Restriction coverage could not be read from Kafka (%s)", cause.javaClass.simpleName)
                }.getOrDefault(false)
            },
            false,
        ).toCompletionStage().await()
        if (!covered || hasFailures() != false) return null
        return clock.instant()
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun hasFailures(): Boolean? = try {
        failures.hasFailures()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        null
    }

    internal companion object {
        /**
         * Kafka Admin settings from the connector block. The YAML config source registers a dotted leaf key
         * with quotes (`"security.protocol"`), which Kafka does not recognise: it would ignore the key and
         * speak PLAINTEXT to a TLS listener. The quotes are removed here. The unquoted name is looked
         * up first, because that is the name an override (properties file or environment) uses.
         */
        fun adminConfig(config: Config): Map<String, Any> {
            val properties = mutableMapOf<String, Any>()
            config.propertyNames.filter { it.startsWith(CONNECTOR_PREFIX) }.forEach { name ->
                val key = name.removePrefix(CONNECTOR_PREFIX).removeSurrounding("\"")
                config.getOptionalValue("$CONNECTOR_PREFIX$key", String::class.java)
                    .or { config.getOptionalValue(name, String::class.java) }
                    .ifPresent { properties[key] = it }
            }
            val bootstrap = config.getOptionalValue(BOOTSTRAP_PROPERTY, String::class.java)
                .orElseGet {
                    config.getOptionalValue("kafka.bootstrap.servers", String::class.java)
                        .orElseGet {
                            config.getValue(
                                "quarkus.smallrye-reactive-messaging.kafka.bootstrap-servers",
                                String::class.java,
                            )
                        }
                }
            properties["bootstrap.servers"] = bootstrap
            properties.putIfAbsent("request.timeout.ms", "10000")
            properties.putIfAbsent("default.api.timeout.ms", "10000")
            return properties
        }

        fun coversAllPartitions(admin: Admin, group: String, topic: String): Boolean {
            val descriptions: Map<String, TopicDescription> = admin.describeTopics(listOf(topic))
                .allTopicNames().toCompletionStage().toCompletableFuture().join()
            val partitions = descriptions.getValue(topic).partitions().map {
                TopicPartition(topic, it.partition())
            }
            if (partitions.isEmpty()) return false
            val committed: Map<TopicPartition, OffsetAndMetadata> = admin.listConsumerGroupOffsets(group)
                .partitionsToOffsetAndMetadata().toCompletionStage().toCompletableFuture().join()
            val specs: Map<TopicPartition, OffsetSpec> = partitions.associateWith { OffsetSpec.latest() }
            val ends = admin.listOffsets(specs).all().toCompletionStage().toCompletableFuture().join()
            val refreshed = admin.describeTopics(listOf(topic))
                .allTopicNames().toCompletionStage().toCompletableFuture().join()
                .getValue(topic).partitions().map { TopicPartition(topic, it.partition()) }.toSet()
            if (partitions.toSet() != refreshed) return false
            return partitions.all { partition ->
                val end = ends.getValue(partition).offset()
                end == 0L || (committed[partition]?.offset() ?: -1L) >= end
            }
        }

        const val CONNECTOR_PREFIX = "mp.messaging.connector.smallrye-kafka."
        const val BOOTSTRAP_PROPERTY = "mp.messaging.incoming.restriction-snapshots-in.bootstrap.servers"
        const val GROUP_PROPERTY = "mp.messaging.incoming.restriction-snapshots-in.group.id"
        const val TOPIC_PROPERTY = "mp.messaging.incoming.restriction-snapshots-in.topic"
        const val DEFAULT_GROUP = "openbank-account-service"
        const val DEFAULT_TOPIC = "openbank.restriction.snapshots"
    }
}
