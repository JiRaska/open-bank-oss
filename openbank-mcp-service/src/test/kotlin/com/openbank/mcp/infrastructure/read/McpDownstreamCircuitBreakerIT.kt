// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.read

import com.openbank.libs.resilience.ResilienceProfiles
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.mcp.infrastructure.customer.CustomerBalanceClient
import com.openbank.mcp.infrastructure.customer.CustomerTransactionClient
import com.sun.net.httpserver.HttpServer
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import jakarta.ws.rs.WebApplicationException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.config.ConfigProvider
import org.eclipse.microprofile.faulttolerance.exceptions.CircuitBreakerOpenException
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Stream-I chaos finding: a downstream outage must open the breaker so the next call fails FAST
 * (not after the read timeout), a 4xx must never open it, and the breaker must recover half-open.
 * Driven against a real HTTP fake through the real MP Rest Client + SmallRye FT interceptors.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class, initArgs = [ResourceArg(name = "db", value = "openbank_mcp_it")])
@QuarkusTestResource(McpDownstreamCircuitBreakerIT.FakeDownstream::class)
class McpDownstreamCircuitBreakerIT {

    @Inject
    @RestClient
    lateinit var balances: CustomerBalanceClient

    @Inject
    @RestClient
    lateinit var transactions: CustomerTransactionClient

    @Inject
    lateinit var registry: MeterRegistry

    private val control: String = ConfigProvider.getConfig()
        .getValue("quarkus.rest-client.balance-service.url", String::class.java)

    private fun set(path: String, status: Int) {
        HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("$control/__status?path=$path&code=$status")).GET().build(),
            HttpResponse.BodyHandlers.discarding(),
        )
    }

    private fun hits(path: String): Int = HttpClient.newHttpClient().send(
        HttpRequest.newBuilder(URI.create("$control/__hits?path=$path")).GET().build(),
        HttpResponse.BodyHandlers.ofString(),
    ).body().toInt()

    @Test
    fun `an outage opens the breaker, the next call fails fast, and half-open recovers`() {
        val account = UUID.randomUUID().toString()
        set("balances", SERVICE_UNAVAILABLE)
        repeat(VOLUME) {
            assertThatThrownBy { balances.getBalances("Bearer t", account) }
                .isInstanceOf(McpDownstreamFault::class.java)
        }
        val before = hits("balances")

        val started = System.nanoTime()
        assertThatThrownBy { balances.getBalances("Bearer t", account) }
            .isInstanceOf(CircuitBreakerOpenException::class.java)
        assertThat((System.nanoTime() - started) / NANOS_PER_MS).`as`("open breaker must fail fast").isLessThan(100)
        assertThat(hits("balances")).`as`("an open breaker must not call the downstream").isEqualTo(before)
        assertThat(registry.meters.map { it.id.name }).anyMatch { it.startsWith("ft.circuitbreaker") }

        // Half-open after the production breaker delay: the downstream recovered, two successes close it.
        set("balances", OK)
        Thread.sleep(HALF_OPEN_WAIT_MS)
        repeat(2) { balances.getBalances("Bearer t", account) }
        repeat(3) { balances.getBalances("Bearer t", account) }
        assertThat(hits("balances")).isEqualTo(before + 5)
    }

    @Test
    fun `a deliberate 4xx never opens the breaker`() {
        // Customer input decides these statuses (a bad argument, an absent or foreign account), so
        // none may count: one customer must not be able to trip the shared per-method breaker.
        val clientErrors = listOf(BAD_REQUEST, FORBIDDEN, NOT_FOUND, CONFLICT, UNPROCESSABLE, TOO_MANY_REQUESTS)
        clientErrors.forEach { code ->
            set("transactions", code)
            repeat(VOLUME * 2) {
                assertThatThrownBy { transactions.listTransactions("Bearer t", UUID.randomUUID().toString(), 5) }
                    .`as`("HTTP $code")
                    .isInstanceOf(WebApplicationException::class.java)
                    .isNotInstanceOf(McpDownstreamFault::class.java)
                    .isNotInstanceOf(CircuitBreakerOpenException::class.java)
            }
        }
        assertThat(hits("transactions")).isEqualTo(VOLUME * 2 * clientErrors.size)
    }

    /** A tiny HTTP downstream whose status per path is set over its own control routes. */
    class FakeDownstream : QuarkusTestResourceLifecycleManager {
        private lateinit var server: HttpServer
        private val status = mutableMapOf("balances" to OK, "transactions" to OK)
        private val hits = mutableMapOf("balances" to AtomicInteger(), "transactions" to AtomicInteger())

        override fun start(): Map<String, String> {
            server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { ex ->
                val q = ex.requestURI.query.orEmpty().split('&')
                    .associate { it.substringBefore('=') to it.substringAfter('=') }
                val path = ex.requestURI.path
                val (code, body) = when {
                    path == "/__status" -> {
                        status[q.getValue("path")] = q.getValue("code").toInt()
                        OK to ""
                    }
                    path == "/__hits" -> OK to hits.getValue(q.getValue("path")).get().toString()
                    path.startsWith("/api/v1/balances") -> served("balances")
                    path.startsWith("/api/v1/transactions") -> served("transactions")
                    else -> NOT_FOUND to ""
                }
                val bytes = body.toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            server.start()
            val url = "http://127.0.0.1:${server.address.port}"
            // No delay override: the half-open step waits out the production delay, so the test
            // exercises the shipped constant rather than depending on an FT config-key spelling.
            return mapOf(
                "quarkus.rest-client.balance-service.url" to url,
                "quarkus.rest-client.transaction-service.url" to url,
            )
        }

        private fun served(path: String): Pair<Int, String> {
            hits.getValue(path).incrementAndGet()
            val code = status.getValue(path)
            return code to if (code == OK) "{}" else ""
        }

        override fun stop() = server.stop(0)
    }

    private companion object {
        const val OK = 200
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val CONFLICT = 409
        const val UNPROCESSABLE = 422
        const val TOO_MANY_REQUESTS = 429
        const val NOT_FOUND = 404
        const val SERVICE_UNAVAILABLE = 503
        const val VOLUME = 10
        const val NANOS_PER_MS = 1_000_000L
        const val HALF_OPEN_WAIT_MS = ResilienceProfiles.Read.CB_DELAY_MS + 1_000L
    }
}
