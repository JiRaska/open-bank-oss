// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.client

import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

class AccountServiceClientStandingTest {

    private val accountId: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")

    @Test
    fun `mayCredit reads the published standing`(): Unit = runBlocking {
        val client = mockk<AccountServiceRestClient>()
        every { client.getAccount(accountId) } returns Uni.createFrom().item(
            AccountSummary(accountId, UUID.randomUUID(), AccountStandingSummary(mayCredit = false)),
        )

        assertThat(AccountServiceClient(client).mayCredit(accountId)).isFalse()
    }

    @Test
    fun `a missing standing is unreadable rather than creditable`(): Unit = runBlocking {
        val client = mockk<AccountServiceRestClient>()
        every { client.getAccount(accountId) } returns Uni.createFrom().item(
            AccountSummary(accountId, UUID.randomUUID(), standing = null),
        )

        assertThat(AccountServiceClient(client).mayCredit(accountId)).isNull()
    }

    @Test
    fun `a failed account read is unreadable`(): Unit = runBlocking {
        val client = mockk<AccountServiceRestClient>()
        every { client.getAccount(accountId) } returns Uni.createFrom().failure(RuntimeException("down"))

        assertThat(AccountServiceClient(client).mayCredit(accountId)).isNull()
    }
}
