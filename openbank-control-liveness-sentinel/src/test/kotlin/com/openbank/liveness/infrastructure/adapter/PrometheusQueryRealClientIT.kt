// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.liveness.infrastructure.adapter

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.liveness.application.workflow.CollectSignalsActivityImpl
import com.sun.net.httpserver.HttpServer
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

/**
 * Drives the REAL MicroProfile REST client (no clientOverride) against a fake Prometheus serving
 * genuine `/api/v1/query` bodies, invoked the way Temporal invokes the activity: from a plain
 * worker thread, through `runOnVertxContext`. Every unit test injects a stub client, so none of
 * them could see a failure that lives in the client/serialisation path.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@QuarkusTestResource(FakePrometheusResource::class)
class PrometheusQueryRealClientIT {

    @Inject
    lateinit var activity: CollectSignalsActivityImpl

    @Inject
    lateinit var registry: MeterRegistry

    private fun onWorkerThread(block: () -> Map<String, Double>): Map<String, Double> {
        val result = AtomicReference<Map<String, Double>>()
        val error = AtomicReference<Throwable>()
        val t = Thread({ runCatching(block).fold(result::set, error::set) }, "temporal-activity-like")
        t.start()
        t.join()
        error.get()?.let { throw AssertionError("activity failed", it) }
        return result.get()
    }

    private fun failures(series: String): Double = registry.find(PrometheusQueryAdapter.QUERY_FAILURES)
        .tag(PrometheusQueryAdapter.QUERY_TAG, series).counter()?.count() ?: 0.0

    @Test
    fun `vector with results is parsed through the real client`() {
        val values = onWorkerThread { activity.collectEventConsumerReport() }
        assertThat(values).containsEntry("openbank.payments.v1", 1.0)
        assertThat(failures("openbank_event_consumer_liveness_producer_only")).isEqualTo(0.0)
    }

    @Test
    fun `empty vector is an empty map, not a failure`() {
        val values = onWorkerThread { activity.collectLineageAuditReport() }
        assertThat(values).isEmpty()
        assertThat(failures("openbank_lineage_audit_unverified_edge")).isEqualTo(0.0)
    }
}

class FakePrometheusResource : QuarkusTestResourceLifecycleManager {
    private lateinit var server: HttpServer

    override fun start(): Map<String, String> {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/query") { ex ->
            val q = ex.requestURI.rawQuery.orEmpty()
            val body = if (q.contains("producer_only")) {
                """{"status":"success","data":{"resultType":"vector","result":[""" +
                    """{"metric":{"__name__":"openbank_event_consumer_liveness_producer_only",""" +
                    """"topic":"openbank.payments.v1"},"value":[1765422900.123,"1"]}]}}"""
            } else {
                """{"status":"success","data":{"resultType":"vector","result":[]}}"""
            }
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        return mapOf("openbank.liveness-sentinel.prometheus-url" to "http://127.0.0.1:${server.address.port}")
    }

    override fun stop() = server.stop(0)
}
