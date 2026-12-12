// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.integration

import com.openbank.billing.infrastructure.adapter.RestAccountContextPort
import com.openbank.billing.it.PostgresRedisTestResource
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

/**
 * Proof through the REAL reactive REST client (not a mock) that balance-service's documented
 * `BALANCE_ROW_ABSENT` 404 body is readable from the client exception, so a never-posted account is an
 * absent fact, while a bare 404 (routing, wrong path) is an outage. Stubbed by a local HTTP server.
 */
@QuarkusTest
@QuarkusTestResource(PostgresRedisTestResource::class)
@QuarkusTestResource(StubAccountBalanceServer::class)
class BalanceRowAbsentClientIT {

    @Inject
    lateinit var port: RestAccountContextPort

    @Test
    fun `a BALANCE_ROW_ABSENT 404 is an absent balance, not an outage`(): Unit = runBlocking {
        val billing = port.resolve(ABSENT, "EUR")!!
        assertThat(billing.context.balance).isNull()
        assertThat(billing.balanceUnavailable).isFalse()
    }

    @Test
    fun `a bare 404 without that code is an outage`(): Unit = runBlocking {
        val billing = port.resolve(BARE, "EUR")!!
        assertThat(billing.context.balance).isNull()
        assertThat(billing.balanceUnavailable).isTrue()
    }

    @Test
    fun `a present balance is read through the same client`(): Unit = runBlocking {
        val billing = port.resolve(PRESENT, "EUR")!!
        assertThat(billing.context.balance).isEqualByComparingTo("12.34")
        assertThat(billing.balanceUnavailable).isFalse()
    }

    companion object {
        const val ABSENT = "acc-row-absent"
        const val BARE = "acc-bare-404"
        const val PRESENT = "acc-present"
    }
}

/** Serves account-service and balance-service paths from one local server. */
class StubAccountBalanceServer : QuarkusTestResourceLifecycleManager {
    private lateinit var server: HttpServer

    override fun start(): Map<String, String> {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/") { ex ->
            val path = ex.requestURI.path
            val (status, body) = when {
                path.startsWith("/api/v1/accounts/") -> {
                    val id = path.removePrefix("/api/v1/accounts/")
                    200 to """{"id":"$id","productId":"prod-1","currencyCode":"EUR","status":"ACTIVE"}"""
                }
                path == "/api/v1/balances/${BalanceRowAbsentClientIT.ABSENT}/EUR" ->
                    404 to """{"error":"NOT_FOUND","code":"BALANCE_ROW_ABSENT","message":"no balance row"}"""
                path == "/api/v1/balances/${BalanceRowAbsentClientIT.PRESENT}/EUR" ->
                    200 to
                        """{"accountId":"${BalanceRowAbsentClientIT.PRESENT}","currency":"EUR","bookedAmount":12.34}"""
                else -> 404 to """{"error":"NOT_FOUND"}"""
            }
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}"
        return mapOf(
            "quarkus.rest-client.account-service.url" to url,
            "quarkus.rest-client.balance-service.url" to url,
        )
    }

    override fun stop() {
        if (::server.isInitialized) server.stop(0)
    }
}
