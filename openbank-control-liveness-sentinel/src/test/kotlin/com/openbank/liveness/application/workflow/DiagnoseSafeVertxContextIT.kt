// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.liveness.application.workflow

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.libs.vertx.runOnSafeVertxContext
import com.openbank.liveness.application.port.out.FindingRepository
import com.openbank.liveness.application.port.out.GitHubProposalPort
import com.openbank.liveness.application.port.out.LlmDiagnosisPort
import com.openbank.liveness.application.port.out.PrometheusQueryPort
import com.openbank.liveness.application.port.out.VectorQueryResult
import com.openbank.liveness.domain.model.ControlMechanism
import com.openbank.liveness.domain.model.FindingSeverity
import com.openbank.liveness.domain.model.FindingStatus
import com.openbank.liveness.domain.model.LivenessFinding
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Reproduces the 2026-12-13 sandbox failure of activity `Diagnose`: an awaited async client followed
 * by `withTransaction`, invoked the way Temporal invokes an activity (a plain worker thread, through
 * the activity's real `runOnVertxContext`). Under the old `Dispatchers.Unconfined` bridge the
 * continuation after the await resumed on the client's thread/context and Hibernate Reactive refused
 * with "requires a safe (isolated) Vert.x sub-context". Every unit test stubs the repository, so none
 * of them could see it.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@QuarkusTestResource(FakeUpstreamsResource::class)
class DiagnoseSafeVertxContextIT {

    @Inject
    lateinit var activity: DiagnoseAndProposeActivityImpl

    @Inject
    lateinit var prometheus: PrometheusQueryPort

    @Inject
    lateinit var findings: FindingRepository

    @Inject
    lateinit var github: GitHubProposalPort

    private fun finding() = LivenessFinding(
        id = UUID.randomUUID().toString(),
        mechanism = ControlMechanism.M3_WORKFLOW_WATCHDOG,
        severity = FindingSeverity.CRITICAL,
        detectedAt = Instant.parse("2026-12-13T03:15:00Z"),
        title = "Stale heartbeat for 'balance-reconciliation'",
        affectedControl = "balance-reconciliation",
        rawMetricValue = BigDecimal("240"),
        threshold = BigDecimal("150"),
    )

    private fun <T> onWorkerThread(block: () -> T): T {
        val result = AtomicReference<T>()
        val error = AtomicReference<Throwable>()
        val t = Thread({ runCatching(block).fold(result::set, error::set) }, "temporal-activity-like")
        t.start()
        t.join()
        error.get()?.let { throw AssertionError("activity failed", it) }
        return result.get()
    }

    private fun stored(id: String) = onWorkerThread { runOnSafeVertxContext { findings.findById(id) } }

    @Test
    fun `diagnose persists after the real LLM gateway call (the live path)`() {
        val f = finding()
        val out = onWorkerThread { activity.diagnose(f, mapOf("age" to 240.0)) }
        assertThat(out.status).isEqualTo(FindingStatus.DIAGNOSED)
        assertThat(out.rootCause).isEqualTo("scheduler pod never started")
        assertThat(stored(f.id)?.status).isEqualTo(FindingStatus.DIAGNOSED)
    }

    @Test
    fun `diagnose persists after an awaited reactive REST client call`() {
        // Same activity code path, with the diagnosis produced by the REAL reactive Prometheus
        // client: its CompletionStage completes on the REST client's own Vert.x context.
        val viaRestClient = object : LlmDiagnosisPort {
            override suspend fun diagnose(finding: LivenessFinding, contextMetrics: Map<String, Double>): String {
                val r = prometheus.queryVector("openbank_event_consumer_liveness_producer_only")
                check(r is VectorQueryResult.Ok) { "stub Prometheus query failed: $r" }
                return "producer-only topics: ${r.values.keys}"
            }

            override suspend fun proposeFixDiff(finding: LivenessFinding, diagnosis: String): String? = null
        }
        val sut = DiagnoseAndProposeActivityImpl(viaRestClient, github, findings)
        val f = finding()
        val out = onWorkerThread { sut.diagnose(f, emptyMap()) }
        assertThat(out.rootCause).contains("openbank.payments.v1")
        assertThat(stored(f.id)?.status).isEqualTo(FindingStatus.DIAGNOSED)
    }
}

class FakeUpstreamsResource : QuarkusTestResourceLifecycleManager {
    private lateinit var server: HttpServer

    override fun start(): Map<String, String> {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/query") { ex ->
            respond(
                ex,
                """{"status":"success","data":{"resultType":"vector","result":[""" +
                    """{"metric":{"__name__":"openbank_event_consumer_liveness_producer_only",""" +
                    """"topic":"openbank.payments.v1"},"value":[1765422900.123,"1"]}]}}""",
            )
        }
        server.createContext("/v1/chat/completions") { ex ->
            ex.requestBody.readAllBytes()
            respond(
                ex,
                """{"choices":[{"index":0,"message":{"role":"assistant",""" +
                    """"content":"scheduler pod never started"},"finish_reason":"stop"}]}""",
            )
        }
        server.start()
        val base = "http://127.0.0.1:${server.address.port}"
        return mapOf(
            "openbank.liveness-sentinel.prometheus-url" to base,
            "openbank.liveness-sentinel.model-endpoint" to "$base/v1",
            "liveness.model.api-key" to "test-only-not-a-secret",
        )
    }

    private fun respond(ex: com.sun.net.httpserver.HttpExchange, body: String) {
        val bytes = body.toByteArray()
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    override fun stop() = server.stop(0)
}
