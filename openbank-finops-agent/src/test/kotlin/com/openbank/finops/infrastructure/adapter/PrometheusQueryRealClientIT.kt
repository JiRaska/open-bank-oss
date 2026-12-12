// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.finops.infrastructure.adapter

import com.openbank.finops.application.workflow.CollectMetricsActivityImpl
import com.openbank.libs.testing.containers.PostgresTestResource
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

/**
 * Drives the REAL MicroProfile REST client against a fake Prometheus, invoked the way Temporal
 * invokes the activity: from a plain worker thread, through `runOnVertxContext`, which runs the
 * query on the Vert.x event loop. With a `CompletableFuture` client return type the reactive client
 * calls blocking, throws `BlockingNotAllowedException`, the adapter swallows it and the signal
 * silently reads 0.0 — this asserts the parsed value instead.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@QuarkusTestResource(FakePrometheusResource::class)
class PrometheusQueryRealClientIT {

    @Inject
    lateinit var activity: CollectMetricsActivityImpl

    private fun onWorkerThread(block: () -> Map<String, Double>): Map<String, Double> {
        val result = AtomicReference<Map<String, Double>>()
        val error = AtomicReference<Throwable>()
        val t = Thread({ runCatching(block).fold(result::set, error::set) }, "temporal-activity-like")
        t.start()
        t.join()
        error.get()?.let { throw AssertionError("activity failed", it) }
        return result.get()
    }

    @Test
    fun `instant query is parsed through the real client on the event loop`() {
        val values = onWorkerThread { activity.collectNatEgressMetrics() }
        assertThat(values).containsEntry("nat_egress_bytes_total", 0.25)
    }
}

class FakePrometheusResource : QuarkusTestResourceLifecycleManager {
    private lateinit var server: HttpServer

    override fun start(): Map<String, String> {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/query") { ex ->
            val bytes = (
                """{"status":"success","data":{"resultType":"vector","result":[""" +
                    """{"metric":{},"value":[1765422900.123,"0.25"]}]}}"""
                ).toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        return mapOf("openbank.finops.prometheus-url" to "http://127.0.0.1:${server.address.port}")
    }

    override fun stop() = server.stop(0)
}
