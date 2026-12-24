// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.testing.gdpr

import com.fasterxml.jackson.databind.ObjectMapper
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import org.eclipse.microprofile.reactive.messaging.Message
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import java.util.function.Function
import java.util.function.Supplier
import javax.sql.DataSource

/**
 * Delivers `PARTY_ERASED` to a service through the in-memory connector and waits until the message is
 * acked or nacked, so that a test sees the committed rows and the published report.
 */
class PartyErasureProbe(private val connector: InMemoryConnector, private val dataSource: DataSource) {

    /** The report as `dataset` to `ACTION:records`. Fails when the message was not acked. */
    fun erase(partyId: UUID, erasedAt: Instant = Instant.now()): Map<String, String> {
        val failure = deliver(partyId, erasedAt)
        check(failure == null) { "PARTY_ERASED was not acked: $failure" }
        val report = ObjectMapper().readTree(sink().received().last().payload)
        check(report.path("partyId").asText() == partyId.toString()) { "the last report is about another party" }
        check(Instant.parse(report.path("erasedAt").asText()) == erasedAt) { "the report answers another erasure" }
        return report.path("items").associate {
            it.path("dataset").asText() to "${it.path("action").asText()}:${it.path("records").asLong()}"
        }
    }

    /** Breaks every write to [table], delivers, and returns how many reports were published nevertheless. */
    fun reportsWhileWritesFail(table: String, partyId: UUID): Int {
        val before = sink().received().size
        update(
            "CREATE FUNCTION erasure_probe_fail() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''probe''; END'",
        )
        update(
            "CREATE TRIGGER erasure_probe BEFORE UPDATE OR DELETE ON $table " +
                "FOR EACH ROW EXECUTE FUNCTION erasure_probe_fail()",
        )
        try {
            checkNotNull(deliver(partyId, Instant.now())) { "a failed erasure was acked" }
        } finally {
            update("DROP TRIGGER erasure_probe ON $table")
            update("DROP FUNCTION erasure_probe_fail()")
        }
        return sink().received().size - before
    }

    fun update(sql: String, vararg parameters: Any?) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                parameters.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
                statement.executeUpdate()
            }
        }
    }

    fun count(from: String, vararg parameters: Any?): Long = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT count(*) FROM $from").use { statement ->
            parameters.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
            statement.executeQuery().let {
                it.next()
                it.getLong(1)
            }
        }
    }

    private fun sink() = connector.sink<String>("erasure-outcomes-out")

    private fun deliver(partyId: UUID, erasedAt: Instant): Throwable? {
        val settled = CompletableFuture<Result<Unit>>()
        val payload = """{"eventType":"PARTY_ERASED","partyId":"$partyId","erasedAt":"$erasedAt",""" +
            """"occurredAt":"$erasedAt","sourceService":"openbank-party-service"}"""
        val message = Message.of(
            payload,
            Supplier<CompletionStage<Void>> {
                settled.complete(Result.success(Unit))
                CompletableFuture.completedFuture(null)
            },
            Function<Throwable, CompletionStage<Void>> { failure ->
                settled.complete(Result.failure(failure))
                CompletableFuture.completedFuture(null)
            },
        )
        connector.source<Message<String>>("party-events-in").runOnVertxContext(true).send(message)
        return settled.get(SETTLE_SECONDS, TimeUnit.SECONDS).exceptionOrNull()
    }

    private companion object {
        const val SETTLE_SECONDS = 60L
    }
}
