// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.rest

import com.openbank.balance.application.port.`in`.BalanceUseCase
import com.openbank.balance.application.port.`in`.GetBalanceQuery
import com.openbank.balance.domain.model.Balance
import com.openbank.balance.infrastructure.client.AccountServiceClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Unit tests for the A1 ownership guard in [BalanceResource] (issue #628).
 * Verifies that GET endpoints enforce X-Customer-Party-Id ↔ account.partyId matching
 * and return 404 (not 403) on mismatch to avoid acting as an existence oracle.
 */
class BalanceOwnershipGuardTest {

    private val accountId = UUID.randomUUID()
    private val ownerPartyId = UUID.randomUUID()
    private val otherPartyId = UUID.randomUUID()

    private fun fakeBalance() = Balance(
        id = UUID.randomUUID(),
        accountId = accountId,
        currency = "CZK",
        bookedAmount = BigDecimal("100.00"),
        availableAmount = BigDecimal("100.00"),
        reservedAmount = BigDecimal.ZERO,
        pendingAmount = BigDecimal.ZERO,
        updatedAt = OffsetDateTime.parse("2026-01-01T00:00:00Z"),
        version = 0L,
    )

    // ------ getBalances -------------------------------------------------------

    @Test
    fun `getBalances without header skips guard and delegates to service`(): Unit = runBlocking {
        val svc = mockk<BalanceUseCase>()
        val client = mockk<AccountServiceClient>()
        val resource = newResource(svc, client)
        coEvery { svc.getBalances(accountId) } returns listOf(fakeBalance())

        val response = resource.getBalances(accountId, customerPartyId = null)

        assertThat(response.status).isEqualTo(200)
        coVerify(exactly = 0) { client.getPartyId(any()) }
    }

    @Test
    fun `getBalances with matching party delegates to service`(): Unit = runBlocking {
        val svc = mockk<BalanceUseCase>()
        val client = mockk<AccountServiceClient>()
        val resource = newResource(svc, client)
        coEvery { client.getPartyId(accountId) } returns ownerPartyId
        coEvery { svc.getBalances(accountId) } returns listOf(fakeBalance())

        val response = resource.getBalances(accountId, customerPartyId = ownerPartyId)

        assertThat(response.status).isEqualTo(200)
    }

    @Test
    fun `getBalances with mismatched party returns 404`(): Unit = runBlocking {
        val client = mockk<AccountServiceClient>()
        coEvery { client.getPartyId(accountId) } returns ownerPartyId
        val resource = newResource(mockk(relaxed = true), client)

        val response = resource.getBalances(accountId, customerPartyId = otherPartyId)

        assertThat(response.status).isEqualTo(404)
    }

    @Test
    fun `getBalances when account not found returns 404`(): Unit = runBlocking {
        val client = mockk<AccountServiceClient>()
        coEvery { client.getPartyId(accountId) } returns null
        val resource = newResource(mockk(relaxed = true), client)

        val response = resource.getBalances(accountId, customerPartyId = ownerPartyId)

        assertThat(response.status).isEqualTo(404)
    }

    // ------ getBalance --------------------------------------------------------

    @Test
    fun `getBalance with matching party delegates to service`(): Unit = runBlocking {
        val svc = mockk<BalanceUseCase>()
        val client = mockk<AccountServiceClient>()
        val resource = newResource(svc, client)
        coEvery { client.getPartyId(accountId) } returns ownerPartyId
        coEvery { svc.getBalance(any<GetBalanceQuery>()) } returns fakeBalance()

        val response = resource.getBalance(accountId, "CZK", asOf = null, customerPartyId = ownerPartyId)

        assertThat(response.status).isEqualTo(200)
    }

    @Test
    fun `getBalance with mismatched party returns 404`(): Unit = runBlocking {
        val client = mockk<AccountServiceClient>()
        coEvery { client.getPartyId(accountId) } returns ownerPartyId
        val resource = newResource(mockk(relaxed = true), client)

        val response = resource.getBalance(accountId, "CZK", asOf = null, customerPartyId = otherPartyId)

        assertThat(response.status).isEqualTo(404)
    }

    @Test
    fun `listHolds without header keeps the service-reader path`(): Unit = runBlocking {
        val svc = mockk<BalanceUseCase>()
        val client = mockk<AccountServiceClient>()
        coEvery { svc.listHolds(accountId) } returns emptyList()
        assertThat(newResource(svc, client).listHolds(accountId, null).status).isEqualTo(200)
        coVerify(exactly = 0) { client.getPartyId(any()) }
        coVerify(exactly = 1) { svc.listHolds(accountId) }
    }

    @Test
    fun `listHolds with matching owner delegates`(): Unit = runBlocking {
        val svc = mockk<BalanceUseCase>()
        val client = mockk<AccountServiceClient>()
        coEvery { client.getPartyId(accountId) } returns ownerPartyId
        coEvery { svc.listHolds(accountId) } returns emptyList()
        assertThat(newResource(svc, client).listHolds(accountId, ownerPartyId).status).isEqualTo(200)
        coVerify(exactly = 1) { svc.listHolds(accountId) }
    }

    @Test
    fun `listHolds with wrong owner returns 404 without reading holds`(): Unit = runBlocking {
        val svc = mockk<BalanceUseCase>()
        val client = mockk<AccountServiceClient>()
        coEvery { client.getPartyId(accountId) } returns ownerPartyId
        assertThat(newResource(svc, client).listHolds(accountId, otherPartyId).status).isEqualTo(404)
        coVerify(exactly = 0) { svc.listHolds(any()) }
    }

    @Test
    fun `listHolds for missing account returns 404 without reading holds`(): Unit = runBlocking {
        val svc = mockk<BalanceUseCase>()
        val client = mockk<AccountServiceClient>()
        coEvery { client.getPartyId(accountId) } returns null
        assertThat(newResource(svc, client).listHolds(accountId, ownerPartyId).status).isEqualTo(404)
        coVerify(exactly = 0) { svc.listHolds(any()) }
    }

    // ------ #17816: a customer-acting caller without the header fails closed ----------------

    @Test
    fun `customer edge without header gets 404 on every read and nothing is read`(): Unit = runBlocking {
        val svc = mockk<BalanceUseCase>()
        val client = mockk<AccountServiceClient>()
        val resource = newResource(svc, client, machine("openbank-edge"))

        assertThat(resource.getBalances(accountId, customerPartyId = null).status).isEqualTo(404)
        assertThat(resource.getBalance(accountId, "CZK", null, customerPartyId = null).status).isEqualTo(404)
        assertThat(resource.listHolds(accountId, customerPartyId = null).status).isEqualTo(404)
        coVerify(exactly = 0) { svc.getBalances(any()) }
        coVerify(exactly = 0) { svc.getBalance(any()) }
        coVerify(exactly = 0) { svc.listHolds(any()) }
    }

    @Test
    fun `customer edge with the owner's header still reads`(): Unit = runBlocking {
        val svc = mockk<BalanceUseCase>()
        val client = mockk<AccountServiceClient>()
        coEvery { client.getPartyId(accountId) } returns ownerPartyId
        coEvery { svc.getBalances(accountId) } returns listOf(fakeBalance())

        val response = newResource(svc, client, machine("openbank-edge")).getBalances(accountId, ownerPartyId)

        assertThat(response.status).isEqualTo(200)
    }

    @Test
    fun `a name-only edge impostor is not treated as the edge and a named machine reader reads by id`(): Unit =
        runBlocking {
            val svc = mockk<BalanceUseCase>()
            coEvery { svc.getBalances(accountId) } returns listOf(fakeBalance())
            val statement = newResource(svc, mockk(), machine("openbank-statement"))
            assertThat(statement.getBalances(accountId, customerPartyId = null).status).isEqualTo(200)
            // The edge is recognised only by a verified azp, never by the username claim alone.
            val impostor = newResource(svc, mockk(), jwt("openbank-other", "service-account-openbank-edge"))
            assertThat(impostor.getBalances(accountId, customerPartyId = null).status).isEqualTo(200)
        }

    private fun newResource(
        svc: BalanceUseCase,
        client: AccountServiceClient,
        caller: SecurityIdentity = QuarkusSecurityIdentity.builder().setAnonymous(true).build(),
    ) = BalanceResource(svc, client).also { it.identity = caller }

    private fun machine(clientId: String) = jwt(clientId, "service-account-$clientId")

    private fun jwt(azp: String, username: String): SecurityIdentity = QuarkusSecurityIdentity.builder()
        .setPrincipal(
            TestJwt(
                mapOf(
                    "sub" to UUID.randomUUID().toString(),
                    "azp" to azp,
                    "preferred_username" to username,
                ),
            ),
        )
        .addRole("ROLE_API")
        .build()

    private class TestJwt(private val claims: Map<String, Any?>) : JsonWebToken {
        override fun getName(): String = claims["preferred_username"] as? String ?: "anonymous"
        override fun getClaimNames(): Set<String> = claims.filterValues { it != null }.keys

        // JsonWebToken.getClaim is generic in T; a test fake can only satisfy it with an unchecked cast.
        @Suppress("UNCHECKED_CAST")
        override fun <T : Any?> getClaim(claimName: String): T = claims[claimName] as T
    }
}
