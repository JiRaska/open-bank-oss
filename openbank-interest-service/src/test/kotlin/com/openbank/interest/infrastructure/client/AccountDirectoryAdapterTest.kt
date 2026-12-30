// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.client

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.UUID

/**
 * The mocks answer at the GENERATED client's boundary (ADR-0319): the generated `AccountsApi`
 * operations return raw JAX-RS `Response`s, which the module facade classifies — a readable 2xx
 * body is the answer, anything else throws. The adapter's own rules sit on top: a listing
 * failure is PROPAGATED, a balance failure degrades to null.
 */
class AccountDirectoryAdapterTest {

    private val client = mockk<AccountServiceClient>()
    private val adapter = AccountDirectoryAdapter().also { it.client = client }

    @Test
    fun `a failed listing is propagated, not turned into an empty page`() {
        every { client.listActiveAccounts(any(), any()) } returns Uni.createFrom().failure(IllegalStateException("503"))

        assertThatThrownBy { adapter.listActiveAccounts("cursor-2", 100).await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage("503")
    }

    @Test
    fun `a successful empty listing is an empty page`() {
        every { client.listActiveAccounts(any(), any()) } returns Uni.createFrom().item(
            okResponse("""{"data":[],"pagination":{"limit":100,"hasNextPage":false}}"""),
        )

        val page = adapter.listActiveAccounts(null, 100).await().indefinitely()

        assertThat(page.items).isEmpty()
        assertThat(page.nextCursor).isNull()
    }

    @Test
    fun `a page with hasNextPage keeps the generated next cursor`() {
        every { client.listActiveAccounts(any(), any()) } returns Uni.createFrom().item(
            mockk<Response>(relaxed = true) {
                every { status } returns 200
                every { hasEntity() } returns true
                every { readEntity(InputStream::class.java) } returns ByteArrayInputStream(
                    """
                    {"data":[],"pagination":{"limit":100,"hasNextPage":true,"nextCursor":"cursor-2"}}
                    """.trimIndent().toByteArray(),
                )
            },
        )

        val page = adapter.listActiveAccounts(null, 100).await().indefinitely()

        assertThat(page.nextCursor).isEqualTo("cursor-2")
    }

    @Test
    fun `a balance failure still degrades to null - it is counted per account by the run`() {
        every { client.getAccountBalance(any(), any()) } returns Uni.createFrom().failure(IllegalStateException("503"))

        assertThat(adapter.bookedBalance(UUID.randomUUID()).await().indefinitely()).isNull()
    }

    @Test
    fun `a returned 404 means an unavailable balance, not a zero balance`() {
        val account = UUID.randomUUID()
        val response = mockk<Response>(relaxed = true)
        every { response.status } returns 404
        every { client.getAccountBalance(account, null) } returns Uni.createFrom().item(response)

        assertThat(adapter.bookedBalance(account).await().indefinitely()).isNull()
        verify(exactly = 1) { response.close() }
    }

    @Test
    fun `a thrown 404 means an unavailable balance, not a zero balance`() {
        val account = UUID.randomUUID()
        val response = mockk<Response>(relaxed = true)
        every { response.status } returns 404
        every { client.getAccountBalance(account, null) } returns
            Uni.createFrom().failure(WebApplicationException(response))

        assertThat(adapter.bookedBalance(account).await().indefinitely()).isNull()
        verify(exactly = 1) { response.close() }
    }

    /** A 2xx `Response` whose body the ADR-0319 facade reads off the stream. */
    private fun okResponse(body: String): Response {
        val response = mockk<Response>()
        every { response.status } returns 200
        every { response.hasEntity() } returns true
        every { response.readEntity(InputStream::class.java) } returns ByteArrayInputStream(body.toByteArray())
        every { response.close() } returns Unit
        return response
    }
}
