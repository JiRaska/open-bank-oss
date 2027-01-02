// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.interest.integration

import com.openbank.libs.testing.containers.PostgresRedisTestResource
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * The ADR-0033 §C fail-safe when account-service **answers** with an error status.
 *
 * A refused connection fails on the caller's Vert.x context; an HTTP error status is mapped on a
 * worker thread. Only the second one used to break: the default profile was resolved, and the claim
 * that follows failed with `HR000068`, so the "never skip withholding" path capitalized nothing.
 * It needs a real socket and a real HTTP capitalization; a mocked port cannot change threads.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_interest_it")],
)
@QuarkusTestResource(value = TaxProfileFailSafeContextIT.RefusingAccountService::class, restrictToAnnotatedClass = true)
class TaxProfileFailSafeContextIT {

    class RefusingAccountService : QuarkusTestResourceLifecycleManager {
        private lateinit var server: HttpServer

        override fun start(): Map<String, String> {
            server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { exchange ->
                requests.incrementAndGet()
                exchange.sendResponseHeaders(UNAUTHORIZED, -1)
                exchange.close()
            }
            server.start()
            return mapOf(
                "quarkus.rest-client.account-service.url" to "http://127.0.0.1:${server.address.port}",
                // This resource forces its own Quarkus boot; the fixed default test port may still be bound.
                "quarkus.http.test-port" to "0",
            )
        }

        override fun stop() = server.stop(0)
    }

    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_OPERATOR"])
    fun `an account-service error status still capitalizes with the fail-safe withholding`() {
        val accountId = UUID.randomUUID()
        val productId = "SAVINGS_FS_${UUID.randomUUID().toString().take(SUFFIX_LENGTH)}"
        post(
            "/api/v1/interest/rates",
            """{"productId":"$productId","currency":"CZK","annualRate":0.365,"effectiveFrom":"2026-01-01",
               "createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z"}""",
        )
        post(
            "/api/v1/interest/accrue",
            """{"accountId":"$accountId","productId":"$productId","balance":100000.00,"currency":"CZK",
               "accrualDate":"2026-01-18"}""",
        )
        val before = requests.get()

        val response = Given {
            contentType("application/json")
        } When {
            post("/api/v1/interest/capitalize/$accountId?productId=$productId&toDate=2026-01-20")
        } Then {
            statusCode(200)
        }

        assertThat(requests.get()).describedAs("the error status really came over HTTP").isGreaterThan(before)
        assertThat(response.extract().path<Float>("taxAmount").toDouble())
            .describedAs("15 % of a 100.00 gross")
            .isEqualTo(15.0)
    }

    private fun post(path: String, body: String) {
        Given {
            contentType("application/json")
            body(body)
        } When {
            post(path)
        } Then {
            statusCode(201)
        }
    }

    private companion object {
        const val UNAUTHORIZED = 401
        const val SUFFIX_LENGTH = 8
        val requests = AtomicInteger()
    }
}
