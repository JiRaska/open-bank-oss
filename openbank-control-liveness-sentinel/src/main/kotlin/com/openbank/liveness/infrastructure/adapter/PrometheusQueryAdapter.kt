// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.liveness.infrastructure.adapter

import com.openbank.liveness.application.port.out.PrometheusQueryPort
import com.openbank.liveness.application.port.out.SignalSeries
import com.openbank.liveness.application.port.out.VectorQueryResult
import com.openbank.liveness.infrastructure.config.LivenessSentinelConfig
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.QueryParam
import kotlinx.coroutines.future.await
import org.eclipse.microprofile.rest.client.RestClientBuilder
import org.jboss.logging.Logger
import java.net.URI
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException

// Return types MUST be `CompletionStage`, not `CompletableFuture`. The reactive REST client only
// treats `CompletionStage`/`Uni` as asynchronous; any other type -- including the concrete
// `CompletableFuture` -- is a BLOCKING call, which on the Vert.x event loop (where the activity's
// `runOnVertxContext` runs it) throws `BlockingNotAllowedException` with a null message. That was
// the live "query failed ... : null" on every sentinel query (#18155).
@Path("/api/v1")
interface PrometheusRestClient {
    @GET
    @Path("/query")
    fun queryInstant(@QueryParam("query") query: String): java.util.concurrent.CompletionStage<PrometheusInstantResult>

    @GET
    @Path("/query_range")
    fun queryRange(
        @QueryParam("query") query: String,
        @QueryParam("start") start: String,
        @QueryParam("end") end: String,
        @QueryParam("step") step: String,
    ): java.util.concurrent.CompletionStage<PrometheusRangeResult>
}

data class PrometheusInstantResult(val status: String, val data: PrometheusInstantData)

data class PrometheusInstantData(val resultType: String, val result: List<PrometheusVectorResult>)

data class PrometheusVectorResult(val metric: Map<String, String>, val value: List<Any>)

data class PrometheusRangeResult(val status: String, val data: PrometheusRangeData)

data class PrometheusRangeData(val resultType: String, val result: List<PrometheusMatrixResult>)

data class PrometheusMatrixResult(val metric: Map<String, String>, val values: List<List<Any>>)

@Startup
@ApplicationScoped
class PrometheusQueryAdapter(private val config: LivenessSentinelConfig, private val registry: MeterRegistry) :
    PrometheusQueryPort {

    private val log = Logger.getLogger(PrometheusQueryAdapter::class.java)

    companion object {
        private const val MILLIS_PER_SECOND = 1000L

        /** Exported as `openbank_sentinel_query_failures_total{query=...}`. */
        const val QUERY_FAILURES = "openbank.sentinel.query.failures"
        const val QUERY_TAG = "query"

        /** Tag value for a query that is not a bare series name; keeps the label set bounded. */
        const val OTHER_QUERY = "other"
        private val BARE_SERIES = Regex("[a-zA-Z_:][a-zA-Z0-9_:]*")

        /** A SHORT, stable tag: the series name when the query is one, never the raw PromQL. */
        fun queryTag(promql: String): String = promql.trim().takeIf { BARE_SERIES.matches(it) } ?: OTHER_QUERY
    }

    // Pre-registered at 0 so `increase(...)` has a baseline: a counter born at 1 on its first
    // failure is invisible to increase() until the second one.
    @PostConstruct
    fun registerFailureCounters() {
        (SignalSeries.ALL + OTHER_QUERY).forEach { failureCounter(it) }
    }

    private fun failureCounter(tag: String): Counter = Counter.builder(QUERY_FAILURES)
        .description("Prometheus queries the control-liveness sentinel could not complete")
        .tag(QUERY_TAG, tag)
        .register(registry)

    /** Test seam: replaces the real REST client so the failure mapping is testable without Quarkus. */
    internal var clientOverride: PrometheusRestClient? = null

    private val realClient: PrometheusRestClient by lazy {
        RestClientBuilder.newBuilder()
            .baseUri(URI.create(config.prometheusUrl()))
            .build(PrometheusRestClient::class.java)
    }

    private val client: PrometheusRestClient get() = clientOverride ?: realClient

    // Logs the exception OBJECT, so the class and stack reach the log. The previous form logged
    // `ex.message`, which was `null` for the live failure -- leaving no way to tell what broke.
    private fun recordFailure(kind: String, promql: String, ex: Throwable) {
        log.warnf(ex, "Prometheus %s query failed for '%s' (%s)", kind, promql, ex.javaClass.name)
        failureCounter(queryTag(promql)).increment()
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun queryInstant(promql: String): Double? = try {
        val result = client.queryInstant(promql).await()
        result.data.result.firstOrNull()
            ?.value?.getOrNull(1)?.toString()?.toDoubleOrNull()
    } catch (cancelled: CancellationException) {
        // Never a query failure: a cancelled activity (e.g. a refused resume) must stop here.
        throw cancelled
    } catch (ex: Exception) {
        recordFailure("instant", promql, ex)
        null
    }

    // Every series is keyed by its most specific label (falls back to __name__) so a multi-series
    // vector — e.g. one WorkflowLivenessWatchdog gauge per job — becomes a label -> value map the
    // detector activities can iterate without a second Prometheus round-trip.
    //
    // A failure is returned as VectorQueryResult.Failed, never as an empty map: an empty vector
    // means "nothing matched", which the detectors read as "nothing stale".
    @Suppress("TooGenericExceptionCaught")
    override suspend fun queryVector(promql: String): VectorQueryResult = try {
        val result = client.queryInstant(promql).await()
        VectorQueryResult.Ok(
            result.data.result.mapNotNull { series ->
                val label = series.metric.entries.firstOrNull { it.key != "__name__" }?.value
                    ?: series.metric["__name__"]
                    ?: return@mapNotNull null
                val value = series.value.getOrNull(1)?.toString()?.toDoubleOrNull() ?: return@mapNotNull null
                label to value
            }.toMap(),
        )
    } catch (cancelled: CancellationException) {
        // Never a query failure: a cancelled activity (e.g. a refused resume) must stop here.
        throw cancelled
    } catch (ex: Exception) {
        recordFailure("vector", promql, ex)
        VectorQueryResult.Failed(promql, ex)
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun queryRange(
        promql: String,
        start: Instant,
        end: Instant,
        step: String,
    ): List<Pair<Instant, Double>> = try {
        val result = client.queryRange(promql, start.toString(), end.toString(), step).await()
        result.data.result.flatMap { series ->
            series.values.mapNotNull { point ->
                val ts = point.getOrNull(0)?.toString()?.toDoubleOrNull()?.let {
                    Instant.ofEpochMilli((it * MILLIS_PER_SECOND).toLong())
                }
                val value = point.getOrNull(1)?.toString()?.toDoubleOrNull()
                if (ts != null && value != null) ts to value else null
            }
        }
    } catch (cancelled: CancellationException) {
        // Never a query failure: a cancelled activity (e.g. a refused resume) must stop here.
        throw cancelled
    } catch (ex: Exception) {
        recordFailure("range", promql, ex)
        emptyList()
    }
}
