// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.liveness.infrastructure.adapter

import com.openbank.liveness.application.port.out.SignalSeries
import com.openbank.liveness.application.port.out.VectorQueryResult
import com.openbank.liveness.infrastructure.config.LivenessSentinelConfig
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

class PrometheusQueryAdapterTest {

    private val promql = "openbank_lineage_audit_unverified_edge"

    // mockk, not a class implementing PrometheusRestClient: a test class implementing that
    // @Path interface is picked up by Quarkus as a SERVER endpoint and breaks every @QuarkusTest
    // in the module with a duplicate-endpoint DeploymentException.

    /** Fails the way the live one did: an exception whose message is null. */
    private fun failingClient(): PrometheusRestClient = mockk {
        every { queryInstant(any()) } returns CompletableFuture.failedFuture(IllegalStateException())
    }

    private fun answeringClient(series: List<PrometheusVectorResult>): PrometheusRestClient = mockk {
        every { queryInstant(any()) } returns CompletableFuture.completedFuture(
            PrometheusInstantResult("success", PrometheusInstantData("vector", series)),
        )
    }

    private fun adapter(client: PrometheusRestClient, registry: SimpleMeterRegistry) =
        PrometheusQueryAdapter(mockk<LivenessSentinelConfig>(), registry).also { it.clientOverride = client }

    private fun failures(registry: SimpleMeterRegistry): Double = registry.find(PrometheusQueryAdapter.QUERY_FAILURES)
        .tag(PrometheusQueryAdapter.QUERY_TAG, promql).counter()?.count() ?: 0.0

    @Test
    fun `a failed vector query is Failed, not an empty map, and is counted per query`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()
        val adapter = adapter(failingClient(), registry)

        val first = adapter.queryVector(promql)
        assertThat(first).isInstanceOf(VectorQueryResult.Failed::class.java)
        assertThat((first as VectorQueryResult.Failed).cause).isInstanceOf(IllegalStateException::class.java)
        assertThat(failures(registry)).isEqualTo(1.0)

        adapter.queryVector(promql)
        assertThat(failures(registry)).isEqualTo(2.0)
    }

    @Test
    fun `an empty but successful vector is Ok and counts no failure`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()

        val result = adapter(answeringClient(emptyList()), registry).queryVector(promql)

        assertThat(result).isEqualTo(VectorQueryResult.Ok(emptyMap()))
        assertThat(failures(registry)).isEqualTo(0.0)
    }

    @Test
    fun `series are keyed by their most specific label`(): Unit = runBlocking {
        val series = listOf(PrometheusVectorResult(mapOf("__name__" to "m", "job" to "a"), listOf(1.0, "42")))

        val result = adapter(answeringClient(series), SimpleMeterRegistry()).queryVector(promql)

        assertThat(result).isEqualTo(VectorQueryResult.Ok(mapOf("a" to 42.0)))
    }

    @Test
    fun `every known series has a failure counter at zero from startup`() {
        val registry = SimpleMeterRegistry()
        adapter(failingClient(), registry).registerFailureCounters()

        SignalSeries.ALL.forEach { series ->
            val counter = registry.find(PrometheusQueryAdapter.QUERY_FAILURES)
                .tag(PrometheusQueryAdapter.QUERY_TAG, series).counter()
            assertThat(counter).describedAs(series).isNotNull
            assertThat(counter!!.count()).isEqualTo(0.0)
        }
    }

    @Test
    fun `a non-bare query is tagged other, never with its raw PromQL`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()

        adapter(failingClient(), registry).queryVector("sum by (job) (rate(x[5m]))")

        assertThat(
            registry.find(PrometheusQueryAdapter.QUERY_FAILURES)
                .tag(PrometheusQueryAdapter.QUERY_TAG, PrometheusQueryAdapter.OTHER_QUERY).counter()!!.count(),
        ).isEqualTo(1.0)
        assertThat(registry.find(PrometheusQueryAdapter.QUERY_FAILURES).counters().map { it.id.getTag("query") })
            .containsOnly(PrometheusQueryAdapter.OTHER_QUERY)
    }

    // The adapter's catch-all sits between the await and the caller's next side effect. When the
    // activity coroutine is cancelled (which is how runOnSafeVertxContext fails a resume the Vert.x
    // context refused), the CancellationException must pass through: swallowed, it became a
    // VectorQueryResult.Failed and the caller carried on to its side effect.
    @Test
    fun `a cancelled query propagates cancellation and the following side effect never runs`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()
        val pending = CompletableFuture<PrometheusInstantResult>()
        val client: PrometheusRestClient = mockk { every { queryInstant(any()) } returns pending }
        val adapter = adapter(client, registry)
        val sideEffect = AtomicBoolean(false)

        val job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            adapter.queryVector(promql)
            sideEffect.set(true)
        }
        job.cancel()
        pending.complete(PrometheusInstantResult("success", PrometheusInstantData("vector", emptyList())))
        job.join()

        assertThat(job.isCancelled).isTrue()
        assertThat(sideEffect.get()).isFalse()
        assertThat(failures(registry)).isEqualTo(0.0)
    }
}
