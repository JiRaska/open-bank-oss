// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.statement.infrastructure.client

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.helpers.test.UniAssertSubscriber
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID

/**
 * A never-posted pocket has no balance-service row (#17802). Only the 404 that carries
 * balance-service's stable `code: BALANCE_ROW_ABSENT` reads as a zero booked balance; a bare 404
 * (unregistered or renamed route, ownership mismatch, a proxy) and every other status stay failures.
 */
class BalanceRestAdapterTest {

    private val accountId: UUID = UUID.randomUUID()
    private val asOf: LocalDate = LocalDate.parse("2026-11-30")
    private val registry = SimpleMeterRegistry()

    private class FailingClient(private val status: Int, private val body: String? = null) : BalanceRestClient {
        override fun pocketBalance(accountId: UUID, currency: String, asOf: String): Uni<BalanceDto> {
            val r = Response.status(status)
            if (body != null) r.entity(body).type(MediaType.APPLICATION_JSON)
            return Uni.createFrom().failure(WebApplicationException(r.build()))
        }
    }

    private fun read(client: BalanceRestClient) =
        BalanceRestAdapter(client, registry).closingBalance(accountId, "EUR", asOf)
            .subscribe().withSubscriber(UniAssertSubscriber.create())

    @Test
    fun `a coded 404 for a never-posted pocket is a zero booked balance, and is counted`() {
        val anchor = read(
            FailingClient(404, """{"error":"NOT_FOUND","code":"BALANCE_ROW_ABSENT","message":"Balance not found"}"""),
        ).awaitItem().item

        assertThat(anchor.amount).isEqualByComparingTo("0")
        assertThat(anchor.currency).isEqualTo("EUR")
        assertThat(anchor.date).isEqualTo(asOf)
        assertThat(registry.counter("openbank_statement_zero_balance_anchor_total", "currency", "EUR").count())
            .isEqualTo(1.0)
    }

    @Test
    fun `a 404 without the stable code is a failure - route gone, ownership mismatch or proxy`() {
        listOf(null, "", """{"error":"not found"}""", """{"error":"NOT_FOUND"}""", "<html>404</html>").forEach { body ->
            read(FailingClient(404, body)).awaitFailure().assertFailedWith(WebApplicationException::class.java)
        }
        assertThat(registry.find("openbank_statement_zero_balance_anchor_total").counter()).isNull()
    }

    @Test
    fun `any other upstream status still fails the read`() {
        listOf(401, 403, 500, 503).forEach { status ->
            read(FailingClient(status, """{"code":"BALANCE_ROW_ABSENT"}"""))
                .awaitFailure()
                .assertFailedWith(WebApplicationException::class.java)
        }
    }
}
