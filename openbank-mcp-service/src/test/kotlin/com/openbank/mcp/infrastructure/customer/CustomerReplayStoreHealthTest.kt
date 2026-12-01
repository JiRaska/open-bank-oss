// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.customer

import io.micrometer.core.instrument.Gauge
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.redis.datasource.ReactiveRedisDataSource
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.operators.multi.processors.BroadcastProcessor
import io.vertx.mutiny.redis.client.Response
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

class CustomerReplayStoreHealthTest {
    private val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    private val ticks = BroadcastProcessor.create<Long>()

    @Test
    fun `a disabled or memory-backed channel has no Valkey health gauge`() {
        CustomerReplayStoreHealth(null, registry, ticks).stop()
        assertThat(registry.scrape()).doesNotContain("openbank_mcp_customer_replay_store_up")
    }

    @Test
    fun `the gauge reflects a bounded write and recovery without customer traffic`(): Unit = runBlocking {
        val ok = mockk<Response> { every { this@mockk.toString() } returns "OK" }
        val redis = mockk<ReactiveRedisDataSource>()
        every { redis.execute("SET", "mcp:customer:health:replay-store", "1", "EX", "60") } returnsMany listOf(
            Uni.createFrom().item(ok),
            Uni.createFrom().nothing(),
            Uni.createFrom().item(ok),
        )
        val store = ValkeyDpopReplayStore(redis, Duration.ofMillis(100), ValkeyKeyHasher("x".repeat(32)))
        val health = CustomerReplayStoreHealth(store, registry, ticks)
        try {
            val gauge = registry.get("openbank.mcp.customer.replay.store.up").gauge()
            assertThat(gauge.value()).isNaN
            ticks.onNext(0)
            awaitValue(gauge, 1.0)
            ticks.onNext(1)
            awaitValue(gauge, 0.0)
            assertThat(registry.scrape()).contains("openbank_mcp_customer_replay_store_up 0.0")
            ticks.onNext(2)
            awaitValue(gauge, 1.0)
        } finally {
            health.stop()
        }
        ticks.onNext(3)
        verify(exactly = 3) { redis.execute("SET", "mcp:customer:health:replay-store", "1", "EX", "60") }
    }

    private suspend fun awaitValue(gauge: Gauge, expected: Double) = withTimeout(5_000L) {
        while (gauge.value() != expected) delay(10)
    }
}
