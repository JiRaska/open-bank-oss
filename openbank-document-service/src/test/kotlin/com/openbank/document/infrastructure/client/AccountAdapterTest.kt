// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.document.infrastructure.client

import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.UUID

/**
 * The CURRENT-account selection is the point of this adapter: SAVINGS is opened alongside CURRENT
 * for every retail onboarding, so "the first account returned" would put a savings IBAN into the
 * framework agreement's Article 2 payment-account clause.
 *
 * The mock answers at the generated client's boundary — a raw JAX-RS `Response` carrying the
 * wire body, which the ADR-0319 facade then classifies — so the test proves the adapter's own
 * mapping (accountNumber -> IBAN clause, productId -> UUID) on top of the generated DTOs.
 */
class AccountAdapterTest {

    private val client = mockk<AccountServiceClient>()
    private val adapter = AccountAdapter().also { it.client = client }
    private val partyId: UUID = UUID.randomUUID()
    private val currentProductId: UUID = UUID.randomUUID()

    private fun account(type: String, iban: String, productId: String = UUID.randomUUID().toString()) =
        """{"id":"${UUID.randomUUID()}","accountNumber":"$iban","accountType":"$type",""" +
            """"productId":"$productId","status":"ACTIVE"}"""

    private fun respond(vararg accounts: String) {
        val body = """{"data":[${accounts.joinToString(",")}]}"""
        every { client.listAccounts(any(), any(), any()) } returns Uni.createFrom().item(pageResponse(body))
    }

    private fun pageResponse(body: String): Response {
        val response = mockk<Response>()
        every { response.status } returns 200
        every { response.hasEntity() } returns true
        every { response.readEntity(InputStream::class.java) } returns ByteArrayInputStream(body.toByteArray())
        every { response.close() } returns Unit
        return response
    }

    @Test
    fun `the CURRENT account is chosen even when a SAVINGS account is returned first`(): Unit = runBlocking {
        respond(
            account("SAVINGS", "CZ9999999999"),
            account("CURRENT", "CZ1111111111", currentProductId.toString()),
        )

        val info = adapter.findCurrentAccount(partyId)

        assertThat(info?.iban).isEqualTo("CZ1111111111")
        assertThat(info?.productId).isEqualTo(currentProductId)
    }

    @Test
    fun `a party with no CURRENT account yields null rather than the wrong account`(): Unit = runBlocking {
        respond(account("SAVINGS", "CZ9999999999"))

        assertThat(adapter.findCurrentAccount(partyId)).isNull()
    }

    @Test
    fun `an empty account page yields null`(): Unit = runBlocking {
        respond()

        assertThat(adapter.findCurrentAccount(partyId)).isNull()
    }

    @Test
    fun `an unreachable account-service fails OPEN — null, not an exception`(): Unit = runBlocking {
        every { client.listAccounts(any(), any(), any()) } returns
            Uni.createFrom().failure(RuntimeException("connection refused"))

        assertThat(adapter.findCurrentAccount(partyId)).isNull()
    }

    @Test
    fun `a malformed productId is caught by the fail-open guard, not propagated`(): Unit = runBlocking {
        respond(account("CURRENT", "CZ1111111111", productId = "not-a-uuid"))

        assertThat(adapter.findCurrentAccount(partyId)).isNull()
    }
}
