// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest

import com.openbank.delegation.application.port.out.OwnershipVerdict
import com.openbank.delegation.application.port.out.ResourceOwnershipClient
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.delegation.infrastructure.persistence.repository.McpConnectRequestStore
import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.authz.CustomerScope
import com.openbank.libs.web.SyntheticTaintContext
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.NotFoundException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.util.UUID

class McpConnectCustomerResourceTest {
    private val store = mockk<McpConnectRequestStore>()
    private val ownership = mockk<ResourceOwnershipClient>()
    private val party = UUID.randomUUID()
    private val account = UUID.randomUUID()
    private val reference = "a".repeat(64)

    @Test
    fun `only the verified edge can list connection requests`() {
        val resource = resource(client = "openbank-services")
        assertThatThrownBy { runBlocking { resource.list(party) } }.isInstanceOf(ForbiddenException::class.java)
        coVerify(exactly = 0) { store.listForParty(any()) }
    }

    @Test
    fun `selection rejects an account whose ownership is unavailable`() {
        pendingReview()
        coEvery { ownership.verifyOwnership(party, DelegationResourceType.ACCOUNT, account) } returns
            OwnershipVerdict.UNVERIFIABLE
        val input = McpConnectCustomerResource.Selection(
            listOf(McpConnectRequestStore.AccountSelection(account, setOf("ACCOUNT_READ_BALANCES"))),
        )
        assertThatThrownBy { runBlocking { resource().select(party, reference, input) } }
            .isInstanceOf(ForbiddenException::class.java)
        coVerify(exactly = 0) { store.select(any(), any(), any(), any()) }
    }

    @Test
    fun `null selected account is rejected before ownership and storage`() {
        pendingReview()
        val input = McpConnectCustomerResource.Selection(listOf(null))
        assertThatThrownBy { runBlocking { resource().select(party, reference, input) } }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("accounts[0] must not be null")
        coVerify(exactly = 0) { ownership.verifyOwnership(any(), any(), any()) }
        coVerify(exactly = 0) { store.select(any(), any(), any(), any()) }
    }

    @Test
    fun `hosted selection requires explicit proposal scope before checking ownership`() {
        val input = McpConnectCustomerResource.Selection(
            listOf(McpConnectRequestStore.AccountSelection(account, setOf("ACCOUNT_PROPOSE_PAYMENT"))),
        )
        for (clientId in listOf("mcp-bank-hosted-chatgpt", "mcp-bank-hosted-claude")) {
            pendingReview(clientId = clientId)
            assertThatThrownBy { runBlocking { resource().selectWithHosted(party, reference, input) } }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessage("hosted connection did not request payment proposal permission")
        }
        coVerify(exactly = 0) { ownership.verifyOwnership(any(), any(), any()) }
        coVerify(exactly = 0) { store.select(any(), any(), any(), any()) }

        coEvery { ownership.verifyOwnership(party, DelegationResourceType.ACCOUNT, account) } returns
            OwnershipVerdict.OWNED
        coEvery { store.select(party, reference, any(), true) } returns true
        pendingReview(scopes = setOf("openid", "mcp:payment:propose"), clientId = "mcp-bank-hosted-chatgpt")
        runBlocking { resource().selectWithHosted(party, reference, input) }
        pendingReview()
        runBlocking { resource().selectWithHosted(party, reference, input) }
        coVerify(exactly = 2) { store.select(party, reference, any(), true) }
    }

    @Test
    fun `combined hosted consent validates the selected account permissions before the signature`() {
        val scopes = setOf("openid", "mcp:payment:propose", "mcp:hosted:read-propose:90d")
        pendingReview(scopes = scopes, clientId = "mcp-bank-hosted-claude")
        fun selection(capabilities: Set<String>) = McpConnectCustomerResource.Selection(
            listOf(McpConnectRequestStore.AccountSelection(account, capabilities)),
        )
        for (incomplete in listOf(setOf("ACCOUNT_READ_BALANCES"), setOf("ACCOUNT_PROPOSE_PAYMENT"))) {
            assertThatThrownBy { runBlocking { resource().selectWithHosted(party, reference, selection(incomplete)) } }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        coVerify(exactly = 0) { store.select(any(), any(), any(), any()) }
        coEvery { ownership.verifyOwnership(party, DelegationResourceType.ACCOUNT, account) } returns
            OwnershipVerdict.OWNED
        coEvery { store.select(party, reference, any(), true) } returns true
        val input = selection(setOf("ACCOUNT_READ_BALANCES", "ACCOUNT_VIEW_DETAILS", "ACCOUNT_PROPOSE_PAYMENT"))
        runBlocking { resource().selectWithHosted(party, reference, input) }
        coVerify(exactly = 1) { store.select(party, reference, input.accounts.filterNotNull(), true) }
    }

    @Test
    fun `null registration scope is rejected before creating the storage model`() {
        val registration = McpConnectIssuerResource.Registration(
            reference,
            party,
            "mcp-local-reference",
            "A".repeat(43),
            "example.test",
            "https://example.test/customer/mcp",
            setOf("openid", null),
            OffsetDateTime.now().plusMinutes(1).toEpochSecond(),
        )
        assertThatThrownBy { registration.toRequest() }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("scopes[1] must not be null")
    }

    @Test
    fun `revocation uses the verified customer's party and returns 204 only on success`() {
        val connectionId = UUID.randomUUID()
        coEvery { store.revoke(party, connectionId) } returns true
        coEvery { store.revoke(OTHER_PARTY, connectionId) } returns false
        val resource = McpConnectCustomerConnectionResource(access(), store, mockk())
        assertThat(runBlocking { resource.revoke(party, connectionId, connectionId.toString()).status }).isEqualTo(204)
        assertThatThrownBy { runBlocking { resource.revoke(OTHER_PARTY, connectionId, connectionId.toString()) } }
            .isInstanceOf(NotFoundException::class.java)
    }

    private fun pendingReview(
        thumbprint: String? = "A".repeat(43),
        scopes: Set<String> = setOf("openid"),
        clientId: String = "mcp-local-reference",
    ) {
        val request = McpConnectRequestStore.Request(
            reference,
            party,
            clientId,
            thumbprint,
            "example.test",
            "https://example.test/customer/mcp",
            scopes,
            OffsetDateTime.now().plusMinutes(1),
        )
        coEvery { store.findForParty(party, reference) } returns
            McpConnectRequestStore.Review(request, emptyList(), null, null, null)
    }

    @Test
    fun `missing and mismatched revocation keys stop before changing state`() {
        val connectionId = UUID.randomUUID()
        val resource = McpConnectCustomerConnectionResource(access(), store, mockk())
        for (key in listOf(null, UUID.randomUUID().toString())) {
            assertThatThrownBy { runBlocking { resource.revoke(party, connectionId, key) } }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        coVerify(exactly = 0) { store.revoke(any(), any()) }
    }

    private fun resource(client: String = "openbank-edge") =
        McpConnectCustomerResource(access(client), store, ownership, SyntheticTaintContext().also { it.tainted = true })

    @Test
    fun `a CustomerContext scope passes only for the edge acting for a named customer`() {
        // The real resolver over the fleet's customer-acting client list, as the mandate routes use it.
        fun scope(client: String, header: UUID?) =
            CustomerContext.resolve(identity(client), header, setOf(CustomerContext.DEFAULT_CUSTOMER_ACTING_CLIENTS))

        // The resolver's own answer first, so a change in CustomerContext cannot hide behind the gate.
        assertThat(scope("openbank-edge", party)).isEqualTo(CustomerScope.Customer(party))
        assertThat(access().requireCustomer(scope("openbank-edge", party))).isEqualTo(party)
        // The edge without the header is MissingCustomer: refused as before (403), never staff reach.
        assertThat(scope("openbank-edge", null)).isEqualTo(CustomerScope.MissingCustomer)
        assertThatThrownBy { access().requireCustomer(scope("openbank-edge", null)) }
            .isInstanceOf(ForbiddenException::class.java)
        // A machine caller that is not customer-acting resolves Unscoped without the header: still refused.
        assertThat(scope("openbank-services", null)).isEqualTo(CustomerScope.Unscoped)
        assertThatThrownBy { access("openbank-services").requireCustomer(scope("openbank-services", null)) }
            .isInstanceOf(ForbiddenException::class.java)
        // Relaying a header does not make another client the edge, although the scope names the party.
        assertThat(scope("openbank-mcp", party)).isEqualTo(CustomerScope.Customer(party))
        assertThatThrownBy { access("openbank-mcp").requireCustomer(scope("openbank-mcp", party)) }
            .isInstanceOf(ForbiddenException::class.java)
    }

    private fun identity(client: String): SecurityIdentity {
        val token = mockk<JsonWebToken>()
        every { token.subject } returns "subject"
        every { token.getClaim<Any?>("azp") } returns client
        every { token.getClaim<Any?>("preferred_username") } returns "service-account-$client"
        return mockk<SecurityIdentity>().also {
            every { it.principal } returns token
            every { it.isAnonymous } returns false
        }
    }

    private fun access(client: String = "openbank-edge"): McpConnectCustomerAccess {
        val token = mockk<JsonWebToken>()
        every { token.subject } returns "subject"
        every { token.getClaim<Any?>("azp") } returns client
        every { token.getClaim<Any?>("preferred_username") } returns "service-account-$client"
        val identity = mockk<SecurityIdentity>()
        every { identity.principal } returns token
        every { identity.isAnonymous } returns false
        return McpConnectCustomerAccess(identity, enabled = true)
    }

    private companion object {
        val OTHER_PARTY: UUID = UUID.randomUUID()
    }
}
