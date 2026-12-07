// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.authz

import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import io.quarkus.security.runtime.QuarkusPrincipal
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import jakarta.ws.rs.NotFoundException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.util.UUID

/** #17843: customer scope comes from the verified `azp`, not from whether the header is present. */
class CustomerContextTest {

    private val clients = setOf("openbank-edge")
    private val owner = UUID.randomUUID()
    private val other = UUID.randomUUID()

    private fun jwt(azp: String?, username: String?): SecurityIdentity = QuarkusSecurityIdentity.builder()
        .setPrincipal(
            mockk<JsonWebToken> {
                every { name } returns (username ?: "anon")
                every { subject } returns "5f0c2a8e"
                every { getClaim<Any?>("azp") } returns azp
                every { getClaim<Any?>("preferred_username") } returns username
            },
        ).build()

    private val edge = jwt("openbank-edge", "service-account-openbank-edge")
    private val staff = jwt("openbank-admin-ui", "alice")
    private val machine = jwt("openbank-statement-service", "service-account-openbank-statement-service")

    @Test
    fun `customer-acting caller without the header fails closed`() {
        val scope = CustomerContext.resolve(edge, null, clients)
        assertThat(scope).isEqualTo(CustomerScope.MissingCustomer)
        assertThat(scope.permits(owner)).isFalse()
        assertThatThrownBy { scope.requireOwnership(owner) }.isInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { scope.requireCustomer() }.isInstanceOf(NotFoundException::class.java)
    }

    @Test
    fun `header present - only the owner passes, unknown owner is refused`() {
        val scope = CustomerContext.resolve(edge, owner, clients)
        assertThat(scope.permits(owner)).isTrue()
        assertThat(scope.permits(other)).isFalse()
        assertThat(scope.permits(null)).isFalse()
        assertThat(scope.requireCustomer()).isEqualTo(owner)
    }

    @Test
    fun `staff and named machines without the header keep their OPA-decided reach`() {
        assertThat(CustomerContext.resolve(staff, null, clients)).isEqualTo(CustomerScope.Unscoped)
        assertThat(CustomerContext.resolve(machine, null, clients)).isEqualTo(CustomerScope.Unscoped)
        CustomerScope.Unscoped.requireOwnership(owner)
    }

    @Test
    fun `a staff caller that sends the header is held to ownership too`() {
        assertThat(CustomerContext.resolve(staff, other, clients).permits(owner)).isFalse()
    }

    @Test
    fun `a spoofed edge username on another client's token is not customer-acting`() {
        val spoof = jwt("openbank-admin-ui", "service-account-openbank-edge")
        assertThat(CustomerContext.isCustomerActing(spoof, clients)).isFalse()
    }

    @Test
    fun `a token issued to the edge client is customer-acting whatever username it carries`() {
        val renamed = jwt("openbank-edge", "alice")
        assertThat(CustomerContext.resolve(renamed, null, clients)).isEqualTo(CustomerScope.MissingCustomer)
    }

    @Test
    fun `an unreadable azp claim fails towards customer-acting`() {
        val broken = QuarkusSecurityIdentity.builder().setPrincipal(
            mockk<JsonWebToken> {
                every { name } returns "x"
                every { getClaim<Any?>("azp") } throws IllegalStateException("bad claim")
            },
        ).build()
        assertThat(CustomerContext.resolve(broken, null, clients)).isEqualTo(CustomerScope.MissingCustomer)
    }

    @Test
    fun `a non-JWT, anonymous or absent identity fails closed outside the test launch mode`() {
        val plain = QuarkusSecurityIdentity.builder().setPrincipal(QuarkusPrincipal("svc")).build()
        val anonymous = QuarkusSecurityIdentity.builder().setAnonymous(true).build()
        assertThat(CustomerContext.resolve(plain, null, clients)).isEqualTo(CustomerScope.MissingCustomer)
        assertThat(CustomerContext.resolve(anonymous, null, clients)).isEqualTo(CustomerScope.MissingCustomer)
        assertThat(CustomerContext.resolve(null, null, clients)).isEqualTo(CustomerScope.MissingCustomer)
        // The CDI resolver, in a non-test launch mode, cannot be configured out of it.
        assertThat(
            CustomerContextResolver(anonymous, CustomerContext.DEFAULT_CUSTOMER_ACTING_CLIENTS, true).scope(null),
        )
            .isEqualTo(CustomerScope.MissingCustomer)
        assertThatThrownBy {
            CustomerContextResolver(anonymous, CustomerContext.DEFAULT_CUSTOMER_ACTING_CLIENTS, false)
        }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a non-JWT identity is unscoped only behind the test-mode switch`() {
        val plain = QuarkusSecurityIdentity.builder().setPrincipal(QuarkusPrincipal("svc")).build()
        assertThat(CustomerContext.resolve(plain, null, clients, absentAzpIsCustomerActing = false))
            .isEqualTo(CustomerScope.Unscoped)
    }

    @Test
    fun `the resolver refuses an empty client list instead of failing open`() {
        assertThatThrownBy {
            CustomerContextResolver(edge, " , ", true)
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(CustomerContextResolver(edge, CustomerContext.DEFAULT_CUSTOMER_ACTING_CLIENTS, true).scope(null))
            .isEqualTo(CustomerScope.MissingCustomer)
    }

    @Test
    fun `a verified JWT with no azp fails towards customer-acting`() {
        assertThat(
            CustomerContext.resolve(jwt(null, "service-account-x"), null, clients),
        ).isEqualTo(CustomerScope.MissingCustomer)
        assertThat(CustomerContext.resolve(jwt("", "alice"), null, clients)).isEqualTo(CustomerScope.MissingCustomer)
    }

    @Test
    fun `the resolver is a startup bean so an empty list fails the boot`() {
        assertThat(
            CustomerContextResolver::class.java.isAnnotationPresent(io.quarkus.runtime.Startup::class.java),
        ).isTrue()
    }

    @Test
    fun `only an explicit test-profile switch lets a claimless JWT through`() {
        val claimless = jwt(null, null)
        assertThat(CustomerContext.resolve(claimless, null, clients)).isEqualTo(CustomerScope.MissingCustomer)
        assertThat(CustomerContext.resolve(claimless, null, clients, absentAzpIsCustomerActing = false))
            .isEqualTo(CustomerScope.Unscoped)
        // The switch never relaxes a token that DOES name a customer-acting client.
        assertThat(CustomerContext.resolve(edge, null, clients, absentAzpIsCustomerActing = false))
            .isEqualTo(CustomerScope.MissingCustomer)
    }

    @Test
    fun `the claimless-JWT switch is refused outside the test launch mode`() {
        // A plain JUnit JVM reports LaunchMode.NORMAL, i.e. what production runs.
        assertThatThrownBy { CustomerContextResolver(edge, CustomerContext.DEFAULT_CUSTOMER_ACTING_CLIENTS, false) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
