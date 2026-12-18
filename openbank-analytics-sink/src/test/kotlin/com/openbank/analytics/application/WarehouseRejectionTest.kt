// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.analytics.application.port.out.DeadLetterRecord
import com.openbank.analytics.application.port.out.DeadLetterSink
import com.openbank.analytics.application.port.out.WarehouseRejectedException
import com.openbank.analytics.infrastructure.clickhouse.ClickHouseClient
import com.openbank.analytics.infrastructure.sink.ClickHouseAnalyticsSink
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.Message
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.Clock
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

/** A rejected write is reported by status and error code; the response text, which quotes the row, is not. */
class WarehouseRejectionTest {

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val url get() = "http://127.0.0.1:${server.address.port}"

    @BeforeEach
    fun startRejecting() {
        server.createContext("/") { exchange ->
            val row = exchange.requestBody.readBytes()
            exchange.responseHeaders.add("X-ClickHouse-Exception-Code", "117")
            exchange.sendResponseHeaders(400, 0)
            exchange.responseBody.use { it.write("Code: 117. Cannot parse: ".toByteArray() + row) }
        }
        server.start()
    }

    @AfterEach
    fun stop() = server.stop(0)

    @Test
    fun `neither the log nor the nack of a rejected bronze write quotes the row`(): Unit = runBlocking {
        val consumer = AnalyticsConsumer().apply {
            sink = ClickHouseAnalyticsSink().also {
                it.mapper = ObjectMapper()
                it.url = url
                it.database = "openbank_analytics"
                it.username = "analytics"
                it.password = Optional.empty()
            }
            deadLetters = object : DeadLetterSink {
                override suspend fun quarantine(record: DeadLetterRecord) = error("not a quarantine case")
            }
            objectMapper = ObjectMapper()
            clock = Clock.systemUTC()
        }
        var nackedWith: Throwable? = null
        val body = """{"eventId":"$EVENT_ID","eventType":"t","aggregateId":"a","payload":{"note":"$ROW_TEXT"}}"""
        val message = Message.of(body, { CompletableFuture.completedFuture(null) }) { cause ->
            nackedWith = cause
            CompletableFuture.completedFuture(null)
        }

        val log = capturingLog { consumer.consume(message) }

        assertThat(nackedWith).isInstanceOf(WarehouseRejectedException::class.java)
        assertThat(nackedWith.toString()).contains("HTTP 400", "117").doesNotContain(ROW_TEXT)
        assertThat(log).contains("WarehouseRejectedException", "HTTP 400", EVENT_ID).doesNotContain(ROW_TEXT)
    }

    @Test
    fun `the shared client reports a rejected insert the same way`(): Unit = runBlocking {
        val client = ClickHouseClient().also {
            it.url = url
            it.database = "openbank_analytics"
            it.username = "analytics"
            it.password = Optional.empty()
        }

        val failure = runCatching { client.insert("dead_letter_events", """{"raw_payload":"$ROW_TEXT"}""") }
            .exceptionOrNull()

        assertThat(failure).isInstanceOf(WarehouseRejectedException::class.java)
        assertThat(failure.toString()).contains("HTTP 400", "117").doesNotContain(ROW_TEXT)
    }

    private suspend fun capturingLog(block: suspend () -> Unit): String {
        val lines = StringBuilder()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                lines.appendLine("${record.message} ${record.parameters?.toList()} ${record.thrown}")
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val logger = Logger.getLogger(AnalyticsConsumer::class.java.name)
        logger.addHandler(handler)
        try {
            block()
        } finally {
            logger.removeHandler(handler)
        }
        return lines.toString()
    }

    private companion object {
        const val EVENT_ID = "11111111-1111-1111-1111-111111111111"
        const val ROW_TEXT = "text of the stored row"
    }
}
