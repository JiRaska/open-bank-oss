// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.kafka

import com.openbank.account.application.port.out.AccountRestrictionFailureStore
import com.openbank.account.application.port.out.AccountRestrictionProjection
import com.openbank.account.application.usecase.AccountRestrictionConflictException
import com.openbank.account.domain.model.restriction.AccountRestriction
import com.openbank.account.domain.model.restriction.AccountRestrictionWatermark
import com.openbank.libs.json.WireDefaults
import com.openbank.libs.restriction.RevisionOutcome
import io.smallrye.reactive.messaging.kafka.api.IncomingKafkaRecordMetadata
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.Message
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

class AccountRestrictionConsumerTest {
    @Test
    fun `malformed payload logging never includes Jackson source excerpts`(): Unit = runBlocking {
        val secret = "SECRET-PAYLOAD-MUST-NOT-LEAK"
        val records = mutableListOf<LogRecord>()
        val logger = Logger.getLogger(AccountRestrictionConsumer::class.java.name)
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                records += record
            }

            override fun flush() = Unit
            override fun close() = Unit
        }
        logger.addHandler(handler)
        logger.level = Level.ALL
        handler.level = Level.ALL
        try {
            val mapper = JsonMapper.builder().also {
                WireDefaults.apply(it)
            }.enable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION).build()
            val consumer = AccountRestrictionConsumer(
                NoopProjection,
                NoopFailureStore,
                mapper,
                Clock.fixed(Instant.EPOCH, ZoneOffset.UTC),
            )
            consumer.consume("{not-json-$secret")
        } finally {
            logger.removeHandler(handler)
        }

        val messages = records.map { java.text.MessageFormat.format(it.message, *(it.parameters ?: emptyArray())) }
        assertThat(messages).anyMatch { it.contains("Dropping unprocessable restriction snapshot") }
        assertThat(messages.joinToString("\n")).doesNotContain(secret)
    }

    @Test
    fun `barrier outage produces no ack or nack before recovery and durable conflict settlement`(): Unit = runBlocking {
        val events = mutableListOf<String>()
        val store = RecoveringFailureStore(events)
        val outcome = Outcome(VALID_PAYLOAD, metadata(), events)
        val consumer = AccountRestrictionConsumer(
            ConflictProjection(events),
            store,
            wireMapper(),
            Clock.fixed(Instant.EPOCH, ZoneOffset.UTC),
        )
        val job = async(start = CoroutineStart.UNDISPATCHED) { consumer.consumeSnapshot(outcome.message) }
        try {
            repeat(3) { index ->
                withTimeout(3_000) { store.started[index].await() }
                assertThat(outcome.acked).isFalse()
                assertThat(outcome.nacked).isNull()
                assertThat(job.isActive).isTrue()
                store.release[index].complete(Unit)
            }
            job.join()
        } finally {
            store.release.forEach { it.complete(Unit) }
            job.cancelAndJoin()
        }

        assertThat(store.attempts).isEqualTo(3)
        assertThat(events).containsExactly("projection", "record:1", "record:2", "record:3", "stored", "nack")
        assertThat(outcome.acked).isFalse()
        assertThat(outcome.nacked).isInstanceOf(AccountRestrictionConflictException::class.java)
    }

    @Test
    fun `malformed exact offset produces no ack or nack before durable barrier write`(): Unit = runBlocking {
        val events = mutableListOf<String>()
        val store = RecoveringFailureStore(events)
        val outcome = Outcome("{not-json", metadata(), events)
        val consumer = AccountRestrictionConsumer(
            NoopProjection,
            store,
            wireMapper(),
            Clock.fixed(Instant.EPOCH, ZoneOffset.UTC),
        )
        val job = async(start = CoroutineStart.UNDISPATCHED) { consumer.consumeSnapshot(outcome.message) }
        try {
            repeat(3) { index ->
                withTimeout(3_000) { store.started[index].await() }
                assertThat(outcome.acked).isFalse()
                assertThat(outcome.nacked).isNull()
                assertThat(job.isActive).isTrue()
                store.release[index].complete(Unit)
            }
            job.join()
        } finally {
            store.release.forEach { it.complete(Unit) }
            job.cancelAndJoin()
        }

        assertThat(store.sources).containsExactly(
            Triple(TOPIC, PARTITION, OFFSET),
            Triple(TOPIC, PARTITION, OFFSET),
            Triple(TOPIC, PARTITION, OFFSET),
        )
        assertThat(events).containsExactly("record:1", "record:2", "record:3", "stored", "ack")
        assertThat(outcome.acked).isTrue()
        assertThat(outcome.nacked).isNull()
    }

    @Test
    fun `retry exhausted projection durably barriers before nack without ack`(): Unit = runBlocking {
        val events = mutableListOf<String>()
        val outcome = Outcome(VALID_PAYLOAD, metadata(), events)
        val failure = BarrierUnavailable("projection permanently unavailable")
        val store = object : AccountRestrictionFailureStore {
            override suspend fun record(topic: String, partition: Int, offset: Long) {
                events += "barrier:$topic:$partition:$offset"
            }

            override suspend fun hasFailures(): Boolean = true
        }
        val projection = object : AccountRestrictionProjection {
            override suspend fun project(incoming: AccountRestriction): RevisionOutcome {
                events += "projection"
                throw failure
            }

            override suspend fun findById(restrictionId: UUID): AccountRestriction? = null
            override suspend fun findForAccount(accountId: UUID, partyId: UUID): List<AccountRestriction> = emptyList()
            override suspend fun findForAccounts(
                accounts: List<Pair<UUID, UUID>>,
            ): Map<UUID, List<AccountRestriction>> = accounts.associate { it.first to emptyList() }
            override suspend fun watermark(): AccountRestrictionWatermark? = null
        }
        val consumer = AccountRestrictionConsumer(
            projection,
            store,
            wireMapper(),
            Clock.fixed(Instant.EPOCH, ZoneOffset.UTC),
        )

        consumer.consumeSnapshot(outcome.message)

        assertThat(events).containsExactly(
            "projection",
            "projection",
            "projection",
            "projection",
            "barrier:$TOPIC:$PARTITION:$OFFSET",
            "nack",
        )
        assertThat(outcome.acked).isFalse()
        assertThat(outcome.nacked).isSameAs(failure)
    }

    @Test
    fun `missing broker metadata neither acks nor nacks and remains cancellable`(): Unit = runBlocking {
        val outcome = Outcome(VALID_PAYLOAD)
        val consumer = AccountRestrictionConsumer(
            NoopProjection,
            NoopFailureStore,
            wireMapper(),
            Clock.fixed(Instant.EPOCH, ZoneOffset.UTC),
        )

        val job = async(start = CoroutineStart.UNDISPATCHED) { consumer.consumeSnapshot(outcome.message) }
        assertThat(job.isActive).isTrue()
        assertThat(outcome.acked).isFalse()
        assertThat(outcome.nacked).isNull()

        withTimeout(3_000) { job.cancelAndJoin() }
        assertThat(job.isCancelled).isTrue()
        assertThat(outcome.acked).isFalse()
        assertThat(outcome.nacked).isNull()
    }

    @Test
    fun `cancelling a stalled barrier write never settles the message`(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val store = object : AccountRestrictionFailureStore {
            override suspend fun record(topic: String, partition: Int, offset: Long) {
                started.complete(Unit)
                awaitCancellation()
            }

            override suspend fun hasFailures(): Boolean = false
        }
        val outcome = Outcome(VALID_PAYLOAD, metadata())
        val consumer = AccountRestrictionConsumer(
            ConflictProjection(mutableListOf()),
            store,
            wireMapper(),
            Clock.fixed(Instant.EPOCH, ZoneOffset.UTC),
        )
        val scope = CoroutineScope(SupervisorJob())
        val job = scope.async(start = CoroutineStart.UNDISPATCHED) { consumer.consumeSnapshot(outcome.message) }
        started.await()

        job.cancel()

        assertThat(job.isCancelled).isTrue()
        assertThat(outcome.acked).isFalse()
        assertThat(outcome.nacked).isNull()
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    private fun metadata(): IncomingKafkaRecordMetadata<Any?, String> {
        @Suppress("UNCHECKED_CAST")
        val metadata = Mockito.mock(
            IncomingKafkaRecordMetadata::class.java,
        ) as IncomingKafkaRecordMetadata<Any?, String>
        Mockito.`when`(metadata.topic).thenReturn(TOPIC)
        Mockito.`when`(metadata.partition).thenReturn(PARTITION)
        Mockito.`when`(metadata.offset).thenReturn(OFFSET)
        return metadata
    }

    private class Outcome(
        payload: String,
        metadata: IncomingKafkaRecordMetadata<Any?, String>? = null,
        private val events: MutableList<String>? = null,
    ) {
        var acked = false
        var nacked: Throwable? = null
        val message: Message<String> = Message.of(
            payload,
            {
                acked = true
                events?.add("ack")
                CompletableFuture.completedFuture(null) as CompletionStage<Void>
            },
            { failure: Throwable ->
                nacked = failure
                events?.add("nack")
                CompletableFuture.completedFuture(null) as CompletionStage<Void>
            },
        ).let { if (metadata == null) it else it.addMetadata(metadata) }
    }

    private class RecoveringFailureStore(private val events: MutableList<String>) : AccountRestrictionFailureStore {
        val started = List(3) { CompletableDeferred<Unit>() }
        val release = List(3) { CompletableDeferred<Unit>() }
        val sources = mutableListOf<Triple<String, Int, Long>>()
        var attempts = 0

        override suspend fun record(topic: String, partition: Int, offset: Long) {
            attempts++
            sources += Triple(topic, partition, offset)
            events += "record:$attempts"
            started[attempts - 1].complete(Unit)
            release[attempts - 1].await()
            if (attempts < 3) throw BarrierUnavailable("database unavailable")
            events += "stored"
        }

        override suspend fun hasFailures(): Boolean = false
    }

    private class ConflictProjection(private val events: MutableList<String>) : AccountRestrictionProjection {
        override suspend fun project(incoming: AccountRestriction): RevisionOutcome {
            events += "projection"
            throw AccountRestrictionConflictException("conflicting revision")
        }

        override suspend fun findById(restrictionId: UUID): AccountRestriction? = null
        override suspend fun findForAccount(accountId: UUID, partyId: UUID): List<AccountRestriction> = emptyList()
        override suspend fun findForAccounts(accounts: List<Pair<UUID, UUID>>): Map<UUID, List<AccountRestriction>> =
            accounts.associate { it.first to emptyList() }
        override suspend fun watermark(): AccountRestrictionWatermark? = null
    }

    private object NoopFailureStore : AccountRestrictionFailureStore {
        override suspend fun record(topic: String, partition: Int, offset: Long) = Unit
        override suspend fun hasFailures(): Boolean = false
    }

    private object NoopProjection : AccountRestrictionProjection {
        override suspend fun project(incoming: AccountRestriction): RevisionOutcome = RevisionOutcome.APPLY
        override suspend fun findById(restrictionId: UUID): AccountRestriction? = null
        override suspend fun findForAccount(accountId: UUID, partyId: UUID): List<AccountRestriction> = emptyList()
        override suspend fun findForAccounts(accounts: List<Pair<UUID, UUID>>): Map<UUID, List<AccountRestriction>> =
            accounts.associate { it.first to emptyList() }
        override suspend fun watermark(): AccountRestrictionWatermark? = null
    }

    private class BarrierUnavailable(message: String) : RuntimeException(message)

    private companion object {
        const val TOPIC = "openbank.restriction.snapshots"
        const val PARTITION = 2
        const val OFFSET = 41L
        val VALID_PAYLOAD =
            """{"schemaVersion":1,"restrictionId":"00000000-0000-4000-8000-000000000201","revision":1,"source":"LEGAL","legalKind":"ENFORCEMENT","scope":{"type":"ACCOUNT","id":"00000000-0000-4000-8000-000000000202"},"disposition":"HOLD","amount":{"type":"FULL"},"tippingOff":"NONE","contentSha256":"${"a".repeat(
                64,
            )}","watermark":"2026-12-10T00:00:00Z"}"""
    }
}

/** The mapper production receives: Quarkus' Jackson 3 mapper with the fleet WireDefaults pins. */
private fun wireMapper() = JsonMapper.builder().also { WireDefaults.apply(it) }.build()
