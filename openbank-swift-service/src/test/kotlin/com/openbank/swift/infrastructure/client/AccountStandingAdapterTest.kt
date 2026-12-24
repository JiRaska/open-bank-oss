// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.client

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.openbank.swift.application.port.out.DebtorStanding
import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

class AccountStandingAdapterTest {
    private val accountId = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
    private val client = mockk<AccountServiceClient>()
    private val adapter = AccountStandingAdapter(client).also { it.self = it }

    @ParameterizedTest(name = "{0} mayDebit={1} restriction={2} -> {3}")
    @CsvSource(
        nullValues = ["-"],
        value = [
            "ACTIVE, true, -, ALLOWED",
            "FROZEN, false, -, REFUSED",
            "CLOSED, false, -, REFUSED",
            "DORMANT, false, -, REFUSED",
            // An ACTIVE account under a legal restriction.
            "ACTIVE, false, ACCOUNT_RESTRICTED, REFUSED",
            // account-service cannot currently tell whether a restriction applies.
            "ACTIVE, false, ACCOUNT_RESTRICTION_UNKNOWN, UNAVAILABLE",
            // The status alone is a definite no, whatever the restriction data says.
            "FROZEN, false, ACCOUNT_RESTRICTION_UNKNOWN, REFUSED",
            // A known status other than ACTIVE is a no, even next to a contradictory yes.
            "FROZEN, true, -, REFUSED",
            "-, true, -, UNAVAILABLE",
            "-, false, -, UNAVAILABLE",
        ],
    )
    fun `only an ACTIVE account with an explicit yes is allowed`(
        status: String?,
        mayDebit: Boolean,
        restriction: String?,
        expected: DebtorStanding,
    ): Unit = runBlocking {
        answer(AccountStandingResponse(accountId, status, StandingDto(mayDebit, restriction)))
        assertThat(adapter.debtorStanding(accountId)).isEqualTo(expected)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{}""",
            """{"id":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","status":"ACTIVE"}""",
            """{"id":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","status":"ACTIVE","standing":{}}""",
            // Another account's answer.
            """{"id":"bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb","status":"ACTIVE","standing":{"mayDebit":true}}""",
        ],
    )
    fun `an incomplete or foreign answer is no answer`(json: String): Unit = runBlocking {
        answer(jacksonObjectMapper().readValue<AccountStandingResponse>(json))
        assertThat(adapter.debtorStanding(accountId)).isEqualTo(DebtorStanding.UNAVAILABLE)
    }

    @ParameterizedTest
    @ValueSource(ints = [401, 403, 500, 503])
    fun `an error status is no answer`(status: Int): Unit = runBlocking {
        every { client.getById(accountId) } returns
            Uni.createFrom().failure(WebApplicationException(Response.status(status).build()))
        assertThat(adapter.debtorStanding(accountId)).isEqualTo(DebtorStanding.UNAVAILABLE)
    }

    @Test
    fun `an unknown account is a definite refusal and does not count as a failed call`(): Unit = runBlocking {
        every { client.getById(accountId) } returns
            Uni.createFrom().failure(WebApplicationException(Response.status(404).build()))
        assertThat(adapter.readWithResilience(accountId)).isNull()
        assertThat(adapter.debtorStanding(accountId)).isEqualTo(DebtorStanding.REFUSED)
    }

    @Test
    fun `an unreachable service is no answer and cancellation is passed on`() {
        every { client.getById(accountId) } returns Uni.createFrom().failure(java.net.ConnectException("refused"))
        assertThat(runBlocking { adapter.debtorStanding(accountId) }).isEqualTo(DebtorStanding.UNAVAILABLE)

        every { client.getById(accountId) } throws CancellationException("shutdown")
        assertThatThrownBy { runBlocking { adapter.debtorStanding(accountId) } }
            .isInstanceOf(CancellationException::class.java)
    }

    private fun answer(response: AccountStandingResponse) {
        every { client.getById(accountId) } returns Uni.createFrom().item(response)
    }
}
