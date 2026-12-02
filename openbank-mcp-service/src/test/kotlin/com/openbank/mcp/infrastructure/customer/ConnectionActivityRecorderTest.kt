// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.customer

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.web.SyntheticTaintContext
import com.openbank.mcp.application.protocol.ToolCallResult
import com.openbank.mcp.infrastructure.mcp.CustomerChannelDeps
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * #16650: the activity side path must never slow or fail the tool call it describes. Each test feeds
 * the recorder a sink in a failure mode and measures the CALLER, not the sink.
 */
class ConnectionActivityRecorderTest {
    private val registry = SimpleMeterRegistry()
    private val release = CountDownLatch(1)
    private val sent = mutableListOf<ConnectionActivityBatch>()
    private var recorder: ConnectionActivityRecorder? = null

    @AfterEach
    fun stop() {
        release.countDown()
        recorder?.stop()
    }

    private fun recorder(capacity: Int, sink: (ConnectionActivityBatch) -> Unit) =
        ConnectionActivityRecorder(
            object : ConnectionActivityClient {
                override fun record(idempotencyKey: String, request: ConnectionActivityBatch) = sink(request)
            },
            registry,
            capacity,
            flushIntervalMs = 3_600_000,
        ).also { recorder = it }

    private fun activity() = ConnectionActivity(
        UUID.randomUUID(),
        "mcp-hosted-reference",
        UUID.randomUUID(),
        null,
        "get_balance",
        "ACCOUNT_READ_BALANCES",
        "ALLOWED",
        Instant.now(),
    )

    private fun count(result: String) =
        registry.get(ConnectionActivityRecorder.METRIC).tag(ConnectionActivityRecorder.TAG, result).counter().count()

    @Test
    fun `a hung delegation-service does not delay the caller`() {
        val r = recorder(capacity = 10) { release.await(30, TimeUnit.SECONDS) }
        val started = System.nanoTime()
        repeat(5) { r.record(activity()) }
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(200)
        assertThat(count("queued")).isEqualTo(5.0)
    }

    @Test
    fun `a full queue drops and counts instead of blocking or throwing`() {
        val r = recorder(capacity = 2) { sent += it }
        val started = System.nanoTime()
        repeat(5) { r.record(activity()) }
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(200)
        assertThat(count("queued")).isEqualTo(2.0)
        assertThat(count("dropped")).isEqualTo(3.0)
        assertThat(r.pending).isEqualTo(2)
    }

    @Test
    fun `a failing delivery is counted and dropped, never retried into the queue`() {
        val r = recorder(capacity = 10) { error("connection refused") }
        repeat(3) { r.record(activity()) }
        assertThat(r.flush()).isEqualTo(3)
        assertThat(count("failed")).isEqualTo(3.0)
        assertThat(r.pending).isZero()
    }

    @Test
    fun `batches are bounded by delegation's per-request ceiling`() {
        val r = recorder(capacity = 250) { sent += it }
        repeat(250) { r.record(activity()) }
        assertThat(r.flush()).isEqualTo(ConnectionActivityRecorder.MAX_BATCH)
        assertThat(sent.single().entries).hasSize(ConnectionActivityRecorder.MAX_BATCH)
        assertThat(count("delivered")).isEqualTo(100.0)
    }

    // ---- the hook on the tool path ----

    private fun deps(r: ConnectionActivityRecorder?) = CustomerChannelDeps().apply {
        tools = mockk { every { capabilityOf(any()) } answers { if (firstArg<String>() == "evil") null else "CAP" } }
        taint = SyntheticTaintContext()
        if (r != null) activity = r
    }

    private val key = GrantKey(UUID.randomUUID(), "mcp-hosted-reference", null, UUID.randomUUID())
    private val ok = CustomerReadTools.Outcome.Allowed(
        ToolCallResult(content = emptyList()),
        "ACCOUNT_PROPOSE_PAYMENT",
        UUID.randomUUID(),
    )

    @Test
    fun `the hook maps outcomes and records only registered, real calls`() {
        val r = recorder(capacity = 10) { sent += it }
        val d = deps(r)
        d.recordActivity(key, CustomerReadTools.PROPOSE_PAYMENT, ok)
        d.recordActivity(key, "get_balance", CustomerReadTools.Outcome.Refused("x", "CAP", unavailable = true))
        d.recordActivity(key, "get_balance", CustomerReadTools.Outcome.DownstreamRejected("x", "CAP"))
        d.recordActivity(key, "evil", CustomerReadTools.Outcome.Refused("unknown tool", null))
        d.taint.tainted = true
        d.recordActivity(key, "get_balance", ok)
        r.flush()
        assertThat(sent.single().entries.map { it.outcome }).containsExactly("PROPOSED", "FAILED", "DENIED")
        assertThat(sent.single().entries.map { it.tool }).doesNotContain("evil")
        val json = ObjectMapper().findAndRegisterModules().writeValueAsString(sent.single().entries.first())
        assertThat(json).doesNotContain("arguments", "iban", "jkt", "keyThumbprint")
    }

    @Test
    fun `a broken recorder cannot fail the tool call`() {
        val d = deps(null) // activity never injected: the side path throws internally
        d.recordActivity(key, "get_balance", ok)
    }
}
