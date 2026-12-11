// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.kafka

import com.openbank.account.application.port.out.AccountRestrictionFailureStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.DescribeTopicsResult
import org.apache.kafka.clients.admin.ListConsumerGroupOffsetsResult
import org.apache.kafka.clients.admin.ListOffsetsResult
import org.apache.kafka.clients.admin.TopicDescription
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.KafkaFuture
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.TopicPartitionInfo
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.Config
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class KafkaAccountRestrictionCoverageTest {
    @Test
    fun `empty partition is covered without a committed offset`() {
        val covered = coversAllPartitions(
            initialPartitions = listOf(0, 1),
            refreshedPartitions = listOf(0, 1),
            committed = mapOf(TopicPartition(TOPIC, 1) to OffsetAndMetadata(4)),
            ends = mapOf(TopicPartition(TOPIC, 0) to 0L, TopicPartition(TOPIC, 1) to 4L),
        )

        assertThat(covered).isTrue()
    }

    @Test
    fun `committed offset equal to end is covered`() {
        val partition = TopicPartition(TOPIC, 0)

        val covered = coversAllPartitions(
            initialPartitions = listOf(0),
            refreshedPartitions = listOf(0),
            committed = mapOf(partition to OffsetAndMetadata(7)),
            ends = mapOf(partition to 7L),
        )

        assertThat(covered).isTrue()
    }

    @Test
    fun `partition addition before end offset read invalidates coverage`() {
        val partition = TopicPartition(TOPIC, 0)

        val covered = coversAllPartitions(
            initialPartitions = listOf(0),
            refreshedPartitions = listOf(0, 1),
            committed = mapOf(partition to OffsetAndMetadata(7)),
            ends = mapOf(partition to 7L),
        )

        assertThat(covered).isFalse()
    }

    @Test
    fun `failure store read error returns unknown before broker access`(): Unit = runBlocking {
        val coverage = KafkaAccountRestrictionCoverage(
            Mockito.mock(Config::class.java),
            object : AccountRestrictionFailureStore {
                override suspend fun record(topic: String, partition: Int, offset: Long) = Unit
                override suspend fun hasFailures(): Boolean = throw BarrierReadUnavailable("database unavailable")
            },
            Clock.fixed(NOW, ZoneOffset.UTC),
        )

        assertThat(coverage.verifiedAt()).isNull()
    }

    @Test
    fun `failure store cancellation is propagated`() {
        val coverage = KafkaAccountRestrictionCoverage(
            Mockito.mock(Config::class.java),
            object : AccountRestrictionFailureStore {
                override suspend fun record(topic: String, partition: Int, offset: Long) = Unit
                override suspend fun hasFailures(): Boolean = throw CancellationException("cancelled")
            },
            Clock.fixed(NOW, ZoneOffset.UTC),
        )

        val thrown = runBlocking {
            runCatching { coverage.verifiedAt() }.exceptionOrNull()
        }

        assertThat(thrown).isInstanceOf(CancellationException::class.java)
            .hasMessage("cancelled")
    }

    private fun coversAllPartitions(
        initialPartitions: List<Int>,
        refreshedPartitions: List<Int>,
        committed: Map<TopicPartition, OffsetAndMetadata>,
        ends: Map<TopicPartition, Long>,
    ): Boolean {
        val admin = Mockito.mock(Admin::class.java)
        val initialDescribe = describeResult(description(initialPartitions))
        val refreshedDescribe = describeResult(description(refreshedPartitions))
        Mockito.`when`(admin.describeTopics(listOf(TOPIC))).thenReturn(initialDescribe, refreshedDescribe)

        val groupOffsets = Mockito.mock(ListConsumerGroupOffsetsResult::class.java)
        Mockito.`when`(groupOffsets.partitionsToOffsetAndMetadata())
            .thenReturn(KafkaFuture.completedFuture(committed))
        Mockito.`when`(admin.listConsumerGroupOffsets(GROUP)).thenReturn(groupOffsets)

        val offsetInfos = ends.mapValues { (_, offset) ->
            Mockito.mock(ListOffsetsResult.ListOffsetsResultInfo::class.java).also {
                Mockito.`when`(it.offset()).thenReturn(offset)
            }
        }
        val listOffsets = Mockito.mock(ListOffsetsResult::class.java)
        Mockito.`when`(listOffsets.all()).thenReturn(KafkaFuture.completedFuture(offsetInfos))
        Mockito.`when`(admin.listOffsets(Mockito.anyMap())).thenReturn(listOffsets)

        return KafkaAccountRestrictionCoverage.coversAllPartitions(admin, GROUP, TOPIC)
    }

    private fun describeResult(description: TopicDescription): DescribeTopicsResult =
        Mockito.mock(DescribeTopicsResult::class.java).also {
            Mockito.`when`(it.allTopicNames())
                .thenReturn(KafkaFuture.completedFuture(mapOf(TOPIC to description)))
        }

    private fun description(partitions: List<Int>): TopicDescription {
        val infos = partitions.map { partition ->
            Mockito.mock(TopicPartitionInfo::class.java).also {
                Mockito.`when`(it.partition()).thenReturn(partition)
            }
        }
        return Mockito.mock(TopicDescription::class.java).also {
            Mockito.`when`(it.partitions()).thenReturn(infos)
        }
    }

    private class BarrierReadUnavailable(message: String) : RuntimeException(message)

    private companion object {
        const val TOPIC = "openbank.restriction.snapshots"
        const val GROUP = "openbank-account-service"
        val NOW: Instant = Instant.parse("2026-12-10T00:00:00Z")
    }
}
