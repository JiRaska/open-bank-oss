// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
package com.openbank.copilot.infrastructure.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.copilot.infrastructure.client.BalanceDto
import com.openbank.copilot.infrastructure.client.BalancesEnvelope
import com.openbank.copilot.infrastructure.client.CustomerEdgeRestClient
import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

/**
 * What the tool says for each answer of the edge. These tests stub [CustomerEdgeRestClient], so
 * they cannot see a wrong wire shape: #2458 changed the client to a bare array that
 * balance-service never sent, and this class stayed green. `CustomerEdgePactConsumerTest` pins the
 * shape, and decodes it into the type the client declares.
 */
class BalanceToolTest {

    private val client = mockk<CustomerEdgeRestClient>()
    private val tool = BalanceTool(client)
    private val accountId = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val args = ObjectMapper().createObjectNode().put("accountId", accountId.toString())

    @Test
    fun `returns formatted balances when the edge responds with balances`(): Unit = runBlocking {
        every { client.getBalances(accountId) } returns Uni.createFrom().item(
            BalancesEnvelope(
                listOf(
                    BalanceDto(
                        currency = "CZK",
                        bookedAmount = BigDecimal("1000.00"),
                        availableAmount = BigDecimal("950.00"),
                    ),
                    BalanceDto(
                        currency = "EUR",
                        bookedAmount = BigDecimal("40.00"),
                        availableAmount = BigDecimal("40.00"),
                    ),
                ),
            ),
        )

        val result = tool.call(args)

        assertThat(result.isError).isFalse()
        assertThat(result.text).contains("CZK: available 950.00, booked 1000.00")
        assertThat(result.text).contains("EUR: available 40.00, booked 40.00")
    }

    @Test
    fun `returns a not-found message when the account has no balances`(): Unit = runBlocking {
        every { client.getBalances(accountId) } returns Uni.createFrom().item(BalancesEnvelope(emptyList()))

        val result = tool.call(args)

        assertThat(result.isError).isFalse()
        assertThat(result.text).contains("No balances found")
    }

    @Test
    fun `rejects a missing accountId argument`(): Unit = runBlocking {
        val result = tool.call(ObjectMapper().createObjectNode())

        assertThat(result.isError).isTrue()
        assertThat(result.text).contains("Missing required")
    }

    @Test
    fun `rejects a malformed accountId argument`(): Unit = runBlocking {
        val result = tool.call(ObjectMapper().createObjectNode().put("accountId", "not-a-uuid"))

        assertThat(result.isError).isTrue()
        assertThat(result.text).contains("not a valid account id")
    }

    @Test
    fun `maps a 403 from the edge to an inaccessible-account message`(): Unit = runBlocking {
        every { client.getBalances(accountId) } returns Uni.createFrom().failure(
            jakarta.ws.rs.WebApplicationException(403),
        )

        val result = tool.call(args)

        assertThat(result.isError).isTrue()
        assertThat(result.text).contains("isn't accessible")
    }

    @Test
    fun `maps any other upstream failure to a service-unavailable message`(): Unit = runBlocking {
        every { client.getBalances(accountId) } returns Uni.createFrom().failure(
            jakarta.ws.rs.WebApplicationException(502),
        )

        val result = tool.call(args)

        assertThat(result.isError).isTrue()
        assertThat(result.text).contains("unavailable")
    }
}
