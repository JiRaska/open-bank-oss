// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.contract

import com.openbank.delegation.application.port.`in`.ResolveMcpClientGrantUseCase
import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.delegation.infrastructure.client.AccountOwnerResponse
import com.openbank.delegation.infrastructure.client.AccountServiceRestClient
import com.openbank.delegation.infrastructure.rest.McpClientGrantResource
import com.openbank.delegation.infrastructure.rest.ResolveMcpClientGrantRequest
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.util.UUID

class McpAccountTypeProjectionTest {
    private val party = UUID.randomUUID()
    private val connection = UUID.randomUUID()
    private val current = UUID.randomUUID()
    private val balanceOnly = UUID.randomUUID()
    private val balanceAndProposal = UUID.randomUUID()
    private val wrongOwner = UUID.randomUUID()
    private val accountReader = mockk<AccountServiceRestClient>()
    private val resolver = mockk<ResolveMcpClientGrantUseCase>()
    private val endpoint =
        McpClientGrantResource(resolver, mockk(), mockk(), accountReader, connectionBindingEnabled = true)
    private val request = ResolveMcpClientGrantRequest(party, "mcp-bank-hosted-chatgpt", connectionId = connection)

    init {
        val jwt = mockk<JsonWebToken>()
        every { jwt.subject } returns UUID.randomUUID().toString()
        every { jwt.getClaim<String>("azp") } returns "openbank-mcp"
        every { jwt.getClaim<String>("preferred_username") } returns "service-account-openbank-mcp"
        endpoint.identity = mockk { every { principal } returns jwt }
        coEvery { resolver.resolveHostedConnection(party, "mcp-bank-hosted-chatgpt", connection) } returns listOf(
            grant(current, DelegationCapability.ACCOUNT_VIEW_DETAILS),
            grant(balanceOnly, DelegationCapability.ACCOUNT_READ_BALANCES),
            grant(
                balanceAndProposal,
                DelegationCapability.ACCOUNT_READ_BALANCES,
                DelegationCapability.ACCOUNT_PROPOSE_PAYMENT,
            ),
            grant(wrongOwner, DelegationCapability.ACCOUNT_VIEW_DETAILS),
        )
        coEvery { accountReader.getAccount(current) } returns AccountOwnerResponse(current, party, "CURRENT")
        coEvery { accountReader.getAccount(wrongOwner) } returns
            AccountOwnerResponse(wrongOwner, UUID.randomUUID(), "SAVINGS")
    }

    @Test
    fun `account types require an explicit lookup, details consent and matching ownership`(): Unit = runBlocking {
        assertThat(endpoint.resolve(request, null).grants).allMatch { it.accountType == null }
        coVerify(exactly = 0) { accountReader.getAccount(any()) }

        val result = endpoint.resolve(request.copy(includeAccountTypes = true), null).grants.associateBy {
            it.resourceId
        }
        assertThat(result.getValue(current).accountType).isEqualTo("CURRENT")
        assertThat(result.getValue(balanceOnly).accountType).isNull()
        assertThat(result.getValue(balanceAndProposal).accountType).isNull()
        assertThat(result.getValue(wrongOwner).accountType).isNull()
        coVerify(exactly = 0) { accountReader.getAccount(balanceOnly) }
        coVerify(exactly = 0) { accountReader.getAccount(balanceAndProposal) }
    }

    private fun grant(account: UUID, vararg granted: DelegationCapability) = mockk<DelegationGrant> {
        every { id } returns UUID.randomUUID()
        every { resourceId } returns account
        every { resourceType } returns DelegationResourceType.ACCOUNT
        every { validTo } returns null
        every { capabilities } returns granted.toSet()
        every { hasCapability(DelegationCapability.ACCOUNT_VIEW_DETAILS) } returns
            (DelegationCapability.ACCOUNT_VIEW_DETAILS in granted)
    }
}
