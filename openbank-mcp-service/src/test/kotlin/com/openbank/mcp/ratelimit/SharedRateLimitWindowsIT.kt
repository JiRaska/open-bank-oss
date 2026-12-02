// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.ratelimit

import com.openbank.mcp.DockerRequirement
import com.openbank.mcp.infrastructure.customer.ValkeyKeyHasher
import com.openbank.mcp.infrastructure.ratelimit.McpRateLimiter
import com.openbank.mcp.infrastructure.ratelimit.McpRateLimiter.Outcome
import com.openbank.mcp.infrastructure.ratelimit.ValkeyRateLimitWindows
import io.quarkus.redis.runtime.datasource.ReactiveRedisDataSourceImpl
import io.vertx.mutiny.core.Vertx
import io.vertx.mutiny.redis.client.Redis
import io.vertx.mutiny.redis.client.RedisAPI
import io.vertx.redis.client.RedisOptions
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import java.time.Duration

/**
 * McpRateLimiter on the SHARED store: two "pods" are two limiters with their own Redis clients
 * against one Valkey. The configured limits must hold for their SUM, which is what makes an HPA safe.
 *
 * Guard-removal proofs (PR evidence): leaving `shared` null on the limiters (per-pod counters) makes
 * the per-minute and in-flight tests red (each pod admits its own full budget); returning ALLOWED from
 * the store-failure branch makes the outage test red.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SharedRateLimitWindowsIT {

    private val valkey: GenericContainer<*> = GenericContainer(DockerImageName.parse("valkey/valkey:9.1.3-alpine"))
        .withExposedPorts(6379)
    private val vertx = Vertx.vertx()
    private val clients = mutableListOf<Redis>()

    @BeforeAll
    fun start() {
        DockerRequirement.require("SharedRateLimitWindowsIT")
        valkey.start()
    }

    @AfterAll
    fun close() {
        clients.forEach { it.close() }
        vertx.closeAndAwait()
        if (valkey.isRunning) valkey.stop()
    }

    private fun windows(url: String = "redis://${valkey.host}:${valkey.firstMappedPort}"): ValkeyRateLimitWindows {
        val client = Redis.createClient(vertx, RedisOptions().setConnectionString(url))
        clients += client
        return ValkeyRateLimitWindows(ReactiveRedisDataSourceImpl(vertx, client, RedisAPI.api(client)), TIMEOUT, HASHER)
    }

    private fun pod(store: ValkeyRateLimitWindows = windows()) = McpRateLimiter(
        enabled = true,
        callsPerMinute = PER_MINUTE,
        callsPerDay = 1000,
        anonymousCallsPerMinute = 10,
        maxInFlight = IN_FLIGHT,
    ).also { it.shared = store }

    @BeforeEach
    fun flush() {
        val url = "redis://${valkey.host}:${valkey.firstMappedPort}"
        val c = Redis.createClient(vertx, RedisOptions().setConnectionString(url))
        clients += c
        RedisAPI.api(c).flushallAndAwait(emptyList())
    }

    @Test
    fun `the per-minute limit holds for the sum of two pods`() {
        val a = pod()
        val b = pod()
        val outcomes = (1..PER_MINUTE * 2).map { i -> (if (i % 2 == 0) a else b).check("agent:x") }
        assertThat(outcomes.count { it == Outcome.ALLOWED }).isEqualTo(PER_MINUTE)
        assertThat(outcomes.count { it == Outcome.THROTTLED_BURST }).isEqualTo(PER_MINUTE)
    }

    @Test
    fun `in-flight slots are shared and returned`() {
        val a = pod()
        val b = pod()
        assertThat(a.tryAcquire("agent:y")).isTrue()
        assertThat(b.tryAcquire("agent:y")).isTrue()
        assertThat(a.tryAcquire("agent:y")).`as`("cap %d reached across pods", IN_FLIGHT).isFalse()
        b.release("agent:y")
        assertThat(a.tryAcquire("agent:y")).isTrue()
    }

    @Test
    fun `an unreachable store refuses, never admits`() {
        val dead = pod(windows("redis://127.0.0.1:1"))
        assertThat(dead.check("agent:z")).isEqualTo(Outcome.UNAVAILABLE)
        assertThat(dead.tryAcquire("agent:z")).isFalse()
    }

    private companion object {
        const val PER_MINUTE = 5
        const val IN_FLIGHT = 2
        val TIMEOUT: Duration = Duration.ofMillis(500)
        val HASHER = ValkeyKeyHasher("0123456789abcdef0123456789abcdef-test-only")
    }
}
