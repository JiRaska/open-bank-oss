// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest

import com.openbank.account.application.port.`in`.AccountUseCase
import com.openbank.account.application.port.`in`.AuthorizationUseCase
import com.openbank.account.domain.model.Account
import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.authz.CustomerContextResolver
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.util.UUID

/** #17843: customer scope is decided by the verified caller, not by the header's presence. */
class AccountCustomerScopeTest {

    private val accountId = UUID.randomUUID()
    private val owner = UUID.randomUUID()
    private val other = UUID.randomUUID()

    private fun caller(azp: String, username: String): SecurityIdentity = QuarkusSecurityIdentity.builder()
        .setPrincipal(
            mockk<JsonWebToken> {
                every { name } returns username
                every { subject } returns "5f0c2a8e"
                every { getClaim<Any?>("azp") } returns azp
                every { getClaim<Any?>("preferred_username") } returns username
            },
        ).build()

    private val edge = caller("openbank-edge", "service-account-openbank-edge")
    private val staff = caller("openbank-admin-ui", "alice")

    private fun resource(useCase: AccountUseCase, who: SecurityIdentity) =
        AccountResource(useCase, mockk(relaxed = true), mockk(relaxed = true)).also {
            it.identity = who
            it.customerContext = CustomerContextResolver(who, CustomerContext.DEFAULT_CUSTOMER_ACTING_CLIENTS, true)
        }

    private fun useCase(): AccountUseCase = mockk(relaxed = true) {
        coEvery { getAccount(any()) } returns mockk<Account>(relaxed = true) {
            every { id } returns accountId
            every { partyId } returns owner
        }
    }

    @Test
    fun `customer edge without the header is refused on reads and writes and nothing is read`(): Unit = runBlocking {
        val uc = useCase()
        val r = resource(uc, edge)
        assertThat(r.getBalance(accountId, null).status).isEqualTo(404)
        assertThat(r.listPockets(accountId, null).status).isEqualTo(404)
        assertThat(r.getAccount(accountId, null).status).isEqualTo(404)
        coVerify(exactly = 0) { uc.getBalance(any()) }
        coVerify(exactly = 0) { uc.listPockets(any()) }
    }

    @Test
    fun `customer edge with the owner's header reads, with another party's header gets 404`(): Unit = runBlocking {
        val r = resource(useCase(), edge)
        assertThat(r.listPockets(accountId, owner).status).isEqualTo(200)
        assertThat(r.listPockets(accountId, other).status).isEqualTo(404)
        assertThat(r.getAccount(accountId, other).status).isEqualTo(404)
    }

    @Test
    fun `a spoofed edge username on a staff client is not customer-acting`(): Unit = runBlocking {
        val spoof = caller("openbank-admin-ui", "service-account-openbank-edge")
        assertThat(resource(useCase(), spoof).listPockets(accountId, null).status).isEqualTo(200)
    }

    @Test
    fun `staff without the header keep their reach and skip the owner lookup`(): Unit = runBlocking {
        val uc = useCase()
        assertThat(resource(uc, staff).listPockets(accountId, null).status).isEqualTo(200)
        coVerify(exactly = 0) { uc.getAccount(any()) }
    }

    @Test
    fun `effective access - customer edge without the header learns nothing`(): Unit = runBlocking {
        val uc = mockk<AuthorizationUseCase>(relaxed = true)
        val r = AuthorizationResource(uc).also {
            it.customerContext = CustomerContextResolver(edge, CustomerContext.DEFAULT_CUSTOMER_ACTING_CLIENTS, true)
        }
        assertThat(r.effective(accountId, null).status).isEqualTo(404)
        coVerify(exactly = 0) { uc.effectiveAccess(any()) }
    }

    @Test
    fun `effective access - customer-scoped read of an account with no owner entry is refused`(): Unit = runBlocking {
        val uc = mockk<AuthorizationUseCase> { coEvery { effectiveAccess(any()) } returns emptyList() }
        val r = AuthorizationResource(uc).also {
            it.customerContext = CustomerContextResolver(edge, CustomerContext.DEFAULT_CUSTOMER_ACTING_CLIENTS, true)
        }
        assertThat(r.effective(accountId, owner).status).isEqualTo(404)
    }

    @Test
    fun `effective access - staff without the header still read`(): Unit = runBlocking {
        val uc = mockk<AuthorizationUseCase> { coEvery { effectiveAccess(any()) } returns emptyList() }
        val r = AuthorizationResource(uc).also {
            it.customerContext = CustomerContextResolver(staff, CustomerContext.DEFAULT_CUSTOMER_ACTING_CLIENTS, true)
        }
        assertThat(r.effective(accountId, null).status).isEqualTo(200)
    }
}
