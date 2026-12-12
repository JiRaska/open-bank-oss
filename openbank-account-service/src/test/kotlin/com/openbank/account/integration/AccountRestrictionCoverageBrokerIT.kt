// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.account.application.port.out.AccountRestrictionCoverage
import com.openbank.account.application.usecase.AccountRestrictionStandingService
import com.openbank.account.infrastructure.kafka.KafkaAccountRestrictionCoverage
import com.openbank.account.integration.AccountRestrictionBrokerResource.Companion.TOPIC
import com.openbank.account.integration.AccountRestrictionBrokerResource.Companion.producer
import com.openbank.account.integration.AccountRestrictionBrokerResource.Companion.snapshot
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.hibernate.reactive.mutiny.Mutiny
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@QuarkusTest
@TestProfile(AccountRestrictionCoverageBrokerIT.IsolatedBrokerProfile::class)
class AccountRestrictionCoverageBrokerIT {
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

    @Inject
    lateinit var sessionFactory: Mutiny.SessionFactory

    @Inject
    lateinit var coverage: AccountRestrictionCoverage

    @BeforeEach
    fun cleanFailures() {
        VertxContextSupport.subscribeAndAwait {
            uni(CoroutineScope(Dispatchers.Unconfined)) {
                sessionFactory.withTransaction {
                    it.createNativeQuery<Any>("DELETE FROM account_restriction_source_failure").executeUpdate()
                }.awaitSuspending()
            }
        }
    }

    @Test
    fun `one caught-up partition cannot prove absence while another partition is unread`() {
        assertThat(coverage).isInstanceOf(KafkaAccountRestrictionCoverage::class.java)
        val bootstrap = ConfigProvider.getConfig().getValue("kafka.bootstrap.servers", String::class.java)
        val group = ConfigProvider.getConfig()
            .getValue("mp.messaging.incoming.restriction-snapshots-in.group.id", String::class.java)
        val queriedAccount = UUID.randomUUID()
        Admin.create(mapOf("bootstrap.servers" to bootstrap)).use { admin ->
            awaitAssigned(admin, group)
            DriverManager.getConnection(
                ConfigProvider.getConfig().getValue("quarkus.datasource.jdbc.url", String::class.java),
                "openbank",
                "openbank_secret",
            ).use { database ->
                val blockedId = UUID.randomUUID()
                val lockKey = "account-restriction:$blockedId"
                database.lock(lockKey)
                producer(bootstrap).use { producer ->
                    val blockedPartition = TopicPartition(TOPIC, 1)
                    val first = producer.send(
                        ProducerRecord(
                            TOPIC,
                            0,
                            UUID.randomUUID().toString(),
                            snapshot(UUID.randomUUID(), UUID.randomUUID()),
                        ),
                    ).get(30, TimeUnit.SECONDS)
                    awaitCommitted(admin, group, TopicPartition(TOPIC, first.partition()), first.offset() + 1)
                    val blocked = producer.send(
                        ProducerRecord(TOPIC, 1, blockedId.toString(), snapshot(blockedId, UUID.randomUUID())),
                    ).get(30, TimeUnit.SECONDS)
                    val blockedEnd = admin.listOffsets(mapOf(blockedPartition to OffsetSpec.latest())).all()
                        .get(5, TimeUnit.SECONDS).getValue(blockedPartition).offset()
                    assertThat(blockedEnd).isEqualTo(blocked.offset() + 1)

                    assertThat(standing(queriedAccount).standing).isNull()

                    database.unlock(lockKey)
                    awaitCommitted(admin, group, blockedPartition, blocked.offset() + 1)

                    assertThat(standing(queriedAccount).standing?.mayDebit).isTrue()
                }
            }
        }
    }

    private fun java.sql.Connection.lock(key: String) = advisoryLock("pg_advisory_lock", key)

    private fun java.sql.Connection.unlock(key: String) = advisoryLock("pg_advisory_unlock", key)

    private fun java.sql.Connection.advisoryLock(function: String, key: String) {
        prepareStatement("SELECT $function(hashtextextended(?, 397))").use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { it.next() }
        }
    }

    private fun standing(account: UUID) = VertxContextSupport.subscribeAndAwait {
        uni(CoroutineScope(Dispatchers.Unconfined)) {
            standingService.standing(account, UUID.randomUUID(), Duration.ofMinutes(5))
        }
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
